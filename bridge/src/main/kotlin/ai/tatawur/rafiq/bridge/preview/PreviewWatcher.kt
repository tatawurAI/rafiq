package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.SessionPort
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Follows the listening ports of live sessions, opens a preview when you ask for one, and ends previews (ADR 0015,
 * "Detection" and "Lifecycle", as amended by ADR 0017).
 *
 * For each session in [liveSessions] it collects [SessionPorts.watch], which already applies the two-poll rule in
 * both directions, and appends `session_ports_changed` whenever the ports your phone may open change: a port comes
 * or goes, or a preview opens or ends on one. A detected port never takes a slot by itself. A slot is claimed only
 * by [request], when your phone asks for a preview of a port: the port is checked again at that moment, then the
 * slot's proxy starts and `preview_available` is appended. When no slot is free, [request] answers with the
 * previews that hold them and closes none. A preview ends, with `preview_ended`, when its port leaves the session's
 * list, the session leaves [liveSessions], its watch ends, the proxy finds the port taken over, you [close] it, or
 * the bridge stops. A watch that ends while its session is still live starts again after [restartAfter], unless
 * listeners cannot be listed on this machine at all ([SessionPorts.listable]).
 *
 * A port the agent's own process listens on is never offered: Claude Code keeps a localhost listener of its own,
 * which is not a page. A dev server the agent starts is a child process with its own name, so it is still offered.
 *
 * Nothing here sends a byte to a detected port.
 *
 * @param append writes an event to the session's log.
 * @param proxies starts and stops the listener of a slot.
 * @param isSignInPort true when the port is the callback port of an open sign-in flow of the session. Such a port
 *   is never a preview, because a login tool's one-shot listener is not a web page.
 * @param folders the folder each port's process runs in, for its label. Looked up once per new port, outside the
 *   lock, so a slow tool never holds up the rest.
 * @param log where operational lines go. Never a ticket or cookie: this class never sees one.
 * @param restartAfter how long a session waits before its ended watch starts again, so a failing tool is not run in
 *   a tight loop.
 */
@Suppress("TooManyFunctions") // One function per thing the watcher follows: sessions, lists, requests, closes.
class PreviewWatcher(
    private val ports: SessionPorts,
    private val registry: PreviewRegistry,
    private val tickets: PreviewTickets,
    private val proxies: SlotListeners,
    private val append: suspend (sessionId: String, payload: EventPayload) -> Unit,
    private val isSignInPort: suspend (sessionId: String, port: Int) -> Boolean = { _, _ -> false },
    private val log: (String) -> Unit = { logger.info(it) },
    private val folders: PortFolders = PortFolders.NONE,
    private val restartAfter: Duration = WATCH_RESTART,
    private val confirmWithin: Duration = CONFIRM_WITHIN,
    private val publishEvery: Duration = PUBLISH_EVERY,
) {
    private val lock = Mutex()
    private val current = HashMap<String, List<SessionPort>>()
    private val watching = HashMap<String, Job>()

    // Previews opened by [request] for a port the watch has not listed yet. A list without the port does not end
    // them until the watch has listed it once, so a tap that beats the second poll keeps its preview. After
    // [confirmWithin] an entry lapses, and a preview whose port is still not listed then ends.
    private val unconfirmed = HashSet<String>()

    // Where the timers of [unconfirmed] and of the publish windows run: the scope [start] was given.
    private var timers: CoroutineScope? = null

    // Sessions whose last list went out less than [publishEvery] ago, and those of them with a change waiting.
    private val windows = HashMap<String, Job>()
    private val waiting = HashSet<String>()

    // The list each session's last `session_ports_changed` held. A session missing here last sent none, or an empty
    // one, which the app shows the same way.
    private val published = HashMap<String, List<OpenPort>>()

    // True while [stop] ends every preview: the next start clears the lists, so none is sent now.
    private var stopping = false

    /** Follows [liveSessions] in [scope] until the scope is cancelled. Call [stop] when the bridge stops. */
    fun start(
        scope: CoroutineScope,
        liveSessions: Flow<Set<String>>,
    ): Job =
        scope.launch {
            timers = this
            liveSessions.collect { sessions -> follow(this@launch, sessions) }
        }

    /** Starts or stops a watch per session so exactly [sessions] are watched. */
    internal suspend fun follow(
        scope: CoroutineScope,
        sessions: Set<String>,
    ) {
        val gone =
            lock.withLock {
                val gone = watching.keys - sessions
                gone.forEach { watching.remove(it)?.cancel() }
                for (id in sessions - watching.keys) {
                    watching[id] = scope.launch { watchSession(id) }
                }
                gone
            }
        gone.forEach { sessionGone(it) }
    }

    /**
     * Collects the session's watch until [follow] cancels it. [follow] sees only changes to the set of live sessions,
     * so a watch that ends while its session stays live is started again here, after [restartAfter].
     */
    private suspend fun watchSession(sessionId: String) {
        while (true) {
            try {
                ports.watch(sessionId).collect { list -> update(sessionId, list) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception, // Any failure ends this session's previews.
            ) {
                log("Preview watch failed for session $sessionId: ${failure.javaClass.simpleName}")
            }
            // The watch ended: a tool failed, or there is no lsof or ss at all. Its previews end either way.
            sessionGone(sessionId)
            if (!ports.listable) return
            delay(restartAfter)
        }
    }

    /** The session's eligible ports are now [list]. */
    internal suspend fun update(
        sessionId: String,
        list: List<SessionPort>,
    ) {
        folders.learn(list)
        lock.withLock {
            current[sessionId] = list
            reconcile()
            publish(sessionId, paced = true)
        }
    }

    /** The session ended or is no longer watched: its previews end. */
    internal suspend fun sessionGone(sessionId: String) =
        lock.withLock {
            current.remove(sessionId)
            registry.all().filter { it.sessionId == sessionId }.forEach { endPreview(it) }
            publish(sessionId)
        }

    /** The proxy found the port of [previewId] no longer the session's. It ends and frees its slot. */
    suspend fun portLost(previewId: String) =
        lock.withLock {
            val preview = registry.lookup(previewId) as? PreviewLookup.Open ?: return@withLock
            // Forget the port until the watch reports it again: it is not the session's now.
            current[preview.preview.sessionId] =
                current[preview.preview.sessionId].orEmpty().filterNot { it.port == preview.preview.port }
            endPreview(preview.preview)
        }

    /** Ends every open preview, when the bridge stops. */
    suspend fun stop() =
        lock.withLock {
            watching.values.forEach(Job::cancel)
            watching.clear()
            current.clear()
            stopping = true
            windows.values.forEach(Job::cancel)
            windows.clear()
            waiting.clear()
            registry.all().forEach { endPreview(it) }
        }

    /**
     * Opens a preview of [port] for [sessionId], when your phone asks. The port must be eligible for the session now,
     * from a fresh [SessionPorts.check], and must not be the agent's own listener or a sign-in's callback port. A port
     * that already has a preview of this session answers that preview. Nothing is closed to make room.
     */
    suspend fun request(
        sessionId: String,
        port: Int,
    ): PortRequest {
        val check = ports.check(sessionId, port)
        if (check !is PortCheck.Eligible || isAgentItself(check.port)) return PortRequest.NotEligible
        folders.learn(listOf(check.port))
        return lock.withLock {
            val existing = registry.all().firstOrNull { it.port == port }
            when {
                existing != null && existing.sessionId == sessionId -> PortRequest.Opened(existing)
                existing != null || isSignInPort(sessionId, port) -> PortRequest.NotEligible
                else -> claim(sessionId, check.port)
            }
        }
    }

    /** Ends [previewId] now and frees its slot. False when it was not open. */
    suspend fun close(previewId: String): Boolean =
        lock.withLock {
            val open = registry.lookup(previewId) as? PreviewLookup.Open ?: return@withLock false
            endPreview(open.preview)
            true
        }

    /** Ends previews whose port is gone or became a sign-in's callback port. Runs under [lock]. */
    private suspend fun reconcile() {
        for (preview in registry.all()) {
            val listed = current[preview.sessionId]?.any { it.port == preview.port } == true
            if (listed) unconfirmed -= preview.id
            val gone = !listed && preview.id !in unconfirmed
            if (gone || isSignInPort(preview.sessionId, preview.port)) endPreview(preview)
        }
    }

    /** Gives [port] a preview if a slot is free, and announces it. Runs under [lock]. */
    private suspend fun claim(
        sessionId: String,
        port: SessionPort,
    ): PortRequest {
        val preview =
            registry.claim(sessionId, port.port, label(port), proxies::open)
                ?: return PortRequest.SlotsBusy(registry.all())
        if (current[sessionId]?.none { it.port == port.port } != false) {
            unconfirmed += preview.id
            awaitListing(preview)
        }
        append(sessionId, EventPayload.PreviewAvailable(preview.id, "${preview.origin}/", preview.label, port.port))
        log("Preview opened: session=$sessionId id=${preview.id} port=${port.port} slot=${preview.slot.publicPort}")
        publish(sessionId)
        return PortRequest.Opened(preview)
    }

    /** Gives [preview], not listed yet, [confirmWithin] to be listed, then asks [lapse] about it. */
    private fun awaitListing(preview: Preview) {
        timers?.launch {
            delay(confirmWithin)
            lapse(preview)
        }
    }

    /**
     * [preview]'s time to be listed is up and the watch has still not listed its port. A slow or failing watch, or a
     * session not watched yet, lists nothing, so a fresh check decides: a port still eligible, or one the check
     * cannot tell, waits another [confirmWithin]; any other answer means the port is gone and the preview ends.
     */
    private suspend fun lapse(preview: Preview) {
        val check = ports.check(preview.sessionId, preview.port)
        val live = check is PortCheck.Eligible || check is PortCheck.Unknown
        lock.withLock {
            when {
                preview.id !in unconfirmed -> {
                    Unit
                }

                live -> {
                    awaitListing(preview)
                }

                else -> {
                    unconfirmed -= preview.id
                    reconcile()
                }
            }
        }
    }

    /** [port]'s label, with the folder [folders] already found for it. */
    private fun label(port: SessionPort): String = label(port.command, folders.folder(port), port.port)

    private suspend fun endPreview(preview: Preview) {
        registry.end(preview.id) ?: return
        unconfirmed -= preview.id
        proxies.close(preview)
        tickets.forget(preview.id)
        append(preview.sessionId, EventPayload.PreviewEnded(preview.id))
        log("Preview ended: session=${preview.sessionId} id=${preview.id} port=${preview.port}")
        publish(preview.sessionId)
    }

    /**
     * The ports your phone may open for [sessionId] now: its listed ports, less the agent's own and sign-in callback
     * ports, with the preview open on each, plus any port of the session with a preview the watch has not listed
     * yet. Rafiq's own ports never reach the list: [SessionPorts] leaves them out.
     */
    private suspend fun openPorts(sessionId: String): List<OpenPort> {
        val previews = registry.all().filter { it.sessionId == sessionId }.associateBy { it.port }
        val listed =
            current[sessionId]
                .orEmpty()
                .filter { !isAgentItself(it) && !isSignInPort(sessionId, it.port) }
                .map { OpenPort(it.port, label(it), previews[it.port]?.id) }
        val unlisted =
            previews.values
                .filter { p ->
                    listed.none { it.port == p.port }
                }.map { OpenPort(it.port, it.label, it.id) }
        return (listed + unlisted).sortedBy { it.port }
    }

    /**
     * Appends `session_ports_changed` when [sessionId]'s list differs from the last one sent. A [paced] change, one
     * the port watch saw, goes out at most once per [publishEvery]: inside that window it waits for the window to
     * close, and the list as it is then goes out, so a listener that comes and goes cannot flood the log. Any other
     * change, a preview opened or ended, goes out at once so the phone shows it, and starts a new window. Runs under
     * [lock].
     */
    private suspend fun publish(
        sessionId: String,
        paced: Boolean = false,
    ) {
        if (stopping) return
        if (paced && sessionId in windows) {
            waiting += sessionId
        } else {
            send(sessionId)
        }
    }

    /** Appends [sessionId]'s list now if it changed, and starts a new window. Runs under [lock]. */
    private suspend fun send(sessionId: String) {
        val ports = openPorts(sessionId)
        if (ports == published[sessionId].orEmpty()) return
        windows.remove(sessionId)?.cancel()
        waiting -= sessionId
        published[sessionId] = ports
        append(sessionId, EventPayload.SessionPortsChanged(ports))
        timers?.let { openWindow(it, sessionId) }
    }

    /** Holds [sessionId]'s next list for [publishEvery], then sends it if anything changed meanwhile. */
    private fun openWindow(
        scope: CoroutineScope,
        sessionId: String,
    ) {
        windows[sessionId] =
            scope.launch {
                delay(publishEvery)
                lock.withLock {
                    windows.remove(sessionId)
                    if (waiting.remove(sessionId)) publish(sessionId, paced = true)
                }
            }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PreviewWatcher::class.java)

        /** How long an ended watch waits before it starts again. */
        val WATCH_RESTART: Duration = 10.seconds

        /** How long a preview opened before its port was listed may wait to be listed: three polls. */
        val CONFIRM_WITHIN: Duration = SessionPorts.POLL_INTERVAL * 3

        /** The shortest time between two lists of open ports of one session. */
        val PUBLISH_EVERY: Duration = 10.seconds

        /** Process names of agents whose own listeners are never a preview. */
        private val AGENT_COMMANDS = setOf("claude")

        /** True when [port] is held by the agent's own process, not by something it started. */
        internal fun isAgentItself(port: SessionPort): Boolean = port.command in AGENT_COMMANDS

        /** The longest label, in characters. */
        const val MAX_LABEL = 60

        /** The longest command name in a label that also names a folder, so the folder keeps room. */
        const val MAX_COMMAND_WITH_FOLDER = 24

        /** Between the parts of a label. Plain ASCII, like the rest of it. */
        const val SEPARATOR = " - "

        /** Ends a folder name cut short to fit. */
        private const val CUT = ".."

        /**
         * `<command> - <folder> - <port>`, or `<command> - <port>` when [folder] is null or cleans to nothing, from an
         * untrusted process name and folder name. Each is printable ASCII only, so no control characters, bidi marks
         * or look-alike letters, and the label is at most [MAX_LABEL] characters. The port is always whole: a long
         * folder is cut and ends in `..`, and a command name is cut to [MAX_COMMAND_WITH_FOLDER] when a folder
         * follows it.
         */
        fun label(
            command: String,
            folder: String?,
            port: Int,
        ): String {
            val suffix = "$SEPARATOR$port"
            val dir = folder?.let(::printable)?.ifEmpty { null }
            val room = if (dir == null) MAX_LABEL - suffix.length else MAX_COMMAND_WITH_FOLDER
            val name = printable(command).take(room).trim().ifEmpty { "process" }
            if (dir == null) return name + suffix
            val left = MAX_LABEL - name.length - SEPARATOR.length - suffix.length
            val shown = if (dir.length <= left) dir else dir.take(left - CUT.length).trim() + CUT
            return name + SEPARATOR + shown + suffix
        }

        private fun printable(text: String): String =
            text
                .take(MAX_SCANNED)
                .filter { it in ' '..'~' }
                .trim()

        // A name longer than this cannot change the label, so the rest is never looked at.
        private const val MAX_SCANNED = 4096
    }
}

/** What [PreviewWatcher.request] did. */
sealed interface PortRequest {
    /** The port has this preview, new or already open. */
    data class Opened(
        val preview: Preview,
    ) : PortRequest

    /** The port is not the session's right now, or is one that is never offered. */
    data object NotEligible : PortRequest

    /** Every slot holds a preview. These are they. None was closed. */
    data class SlotsBusy(
        val previews: List<Preview>,
    ) : PortRequest
}

/** Points a slot's listener at a preview and back at nothing. [PreviewProxy] is the real one. */
interface SlotListeners {
    /** Serves [preview] on its slot, whose port is already bound. False when the slot has no listener. */
    fun open(preview: Preview): Boolean

    /** Stops serving [preview]: closes every socket of it. The slot's port stays bound and answers 503. */
    fun close(preview: Preview)
}
