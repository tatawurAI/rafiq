package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.SessionPort
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.protocol.EventPayload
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
 * Turns the listening ports of live sessions into previews (ADR 0015, "Detection" and "Lifecycle").
 *
 * For each session in [liveSessions] it collects [SessionPorts.watch], which already applies the two-poll rule in
 * both directions. A port in a session's list becomes a preview when a slot is free: the slot's proxy starts, then
 * `preview_available` is appended. A preview ends, with `preview_ended`, when its port leaves the list, the session
 * leaves [liveSessions], its watch ends, the proxy finds the port taken over, or the bridge stops. Each time a slot
 * frees, ports that were waiting for one get it. A watch that ends while its session is still live starts again
 * after [restartAfter], unless listeners cannot be listed on this machine at all ([SessionPorts.listable]).
 *
 * A port the agent's own process listens on is never a preview: Claude Code keeps a localhost listener of its own,
 * which is not a page, and would otherwise hold a slot for every session it runs in. A dev server the agent starts
 * is a child process with its own name, so it is still offered.
 *
 * Nothing here sends a byte to a detected port.
 *
 * @param append writes an event to the session's log.
 * @param proxies starts and stops the listener of a slot.
 * @param isSignInPort true when the port is the callback port of an open sign-in flow of the session. Such a port
 *   is never a preview, because a login tool's one-shot listener is not a web page.
 * @param log where operational lines go. Never a ticket or cookie: this class never sees one.
 * @param restartAfter how long a session waits before its ended watch starts again, so a failing tool is not run in
 *   a tight loop.
 */
class PreviewWatcher(
    private val ports: SessionPorts,
    private val registry: PreviewRegistry,
    private val tickets: PreviewTickets,
    private val proxies: SlotListeners,
    private val append: suspend (sessionId: String, payload: EventPayload) -> Unit,
    private val isSignInPort: suspend (sessionId: String, port: Int) -> Boolean = { _, _ -> false },
    private val log: (String) -> Unit = { logger.info(it) },
    private val restartAfter: Duration = WATCH_RESTART,
) {
    private val lock = Mutex()
    private val current = HashMap<String, List<SessionPort>>()
    private val watching = HashMap<String, Job>()

    /** Follows [liveSessions] in [scope] until the scope is cancelled. Call [stop] when the bridge stops. */
    fun start(
        scope: CoroutineScope,
        liveSessions: Flow<Set<String>>,
    ): Job =
        scope.launch {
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
    ) = lock.withLock {
        current[sessionId] = list
        reconcile()
    }

    /** The session ended or is no longer watched: its previews end. */
    internal suspend fun sessionGone(sessionId: String) =
        lock.withLock {
            current.remove(sessionId)
            reconcile()
        }

    /** The proxy found the port of [previewId] no longer the session's. It ends, and waiting ports get its slot. */
    suspend fun portLost(previewId: String) =
        lock.withLock {
            val preview = registry.lookup(previewId) as? PreviewLookup.Open ?: return@withLock
            // Forget the port until the watch reports it again, so the same owner change cannot reopen it at once.
            current[preview.preview.sessionId] =
                current[preview.preview.sessionId].orEmpty().filterNot { it.port == preview.preview.port }
            endPreview(preview.preview)
            reconcile()
        }

    /** Ends every open preview, when the bridge stops. */
    suspend fun stop() =
        lock.withLock {
            watching.values.forEach(Job::cancel)
            watching.clear()
            current.clear()
            registry.all().forEach { endPreview(it) }
        }

    /** Ends previews whose port is gone and opens previews for ports that have none. Runs under [lock]. */
    private suspend fun reconcile() {
        for (preview in registry.all()) {
            val stillThere = current[preview.sessionId].orEmpty().any { it.port == preview.port }
            if (!stillThere || isSignInPort(preview.sessionId, preview.port)) endPreview(preview)
        }
        for ((sessionId, list) in current) {
            list
                .filter { !isAgentItself(it) && !isSignInPort(sessionId, it.port) }
                .forEach { port -> offer(sessionId, port) }
        }
    }

    /** Gives [port] a preview if a slot is free, and announces it. */
    private suspend fun offer(
        sessionId: String,
        port: SessionPort,
    ) {
        val preview =
            registry.claim(sessionId, port.port, label(port.command, port.port), proxies::open) ?: return
        append(sessionId, EventPayload.PreviewAvailable(preview.id, "${preview.origin}/", preview.label, port.port))
        log("Preview opened: session=$sessionId id=${preview.id} port=${port.port} slot=${preview.slot.publicPort}")
    }

    private suspend fun endPreview(preview: Preview) {
        registry.end(preview.id) ?: return
        proxies.close(preview)
        tickets.forget(preview.id)
        append(preview.sessionId, EventPayload.PreviewEnded(preview.id))
        log("Preview ended: session=${preview.sessionId} id=${preview.id} port=${preview.port}")
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PreviewWatcher::class.java)

        /** How long an ended watch waits before it starts again. */
        val WATCH_RESTART: Duration = 10.seconds

        /** Process names of agents whose own listeners are never a preview. */
        private val AGENT_COMMANDS = setOf("claude")

        /** True when [port] is held by the agent's own process, not by something it started. */
        internal fun isAgentItself(port: SessionPort): Boolean = port.command in AGENT_COMMANDS

        /** The longest label, in characters. */
        const val MAX_LABEL = 60

        /**
         * `<command> on port <n>`, from an untrusted process name: printable ASCII only, so no control characters,
         * bidi marks or look-alike letters, and at most [MAX_LABEL] characters in all.
         */
        fun label(
            command: String,
            port: Int,
        ): String {
            val suffix = " on port $port"
            val name =
                command
                    .take(MAX_SCANNED)
                    .filter { it in ' '..'~' }
                    .trim()
                    .take(MAX_LABEL - suffix.length)
                    .trim()
                    .ifEmpty { "process" }
            return name + suffix
        }

        // A name longer than this cannot change the label, so the rest is never looked at.
        private const val MAX_SCANNED = 4096
    }
}

/** Points a slot's listener at a preview and back at nothing. [PreviewProxy] is the real one. */
interface SlotListeners {
    /** Serves [preview] on its slot, whose port is already bound. False when the slot has no listener. */
    fun open(preview: Preview): Boolean

    /** Stops serving [preview]: closes every socket of it. The slot's port stays bound and answers 503. */
    fun close(preview: Preview)
}
