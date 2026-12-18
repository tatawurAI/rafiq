package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.net.SessionRoots
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.PreviewPath
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import kotlin.time.Duration

/** What [Previews.open] did. */
sealed interface OpenResult {
    /** [response] holds the ticket URL, which is a credential until used. */
    class Opened(
        val preview: Preview,
        val response: PreviewOpenResponse,
    ) : OpenResult {
        override fun toString(): String = "Opened(preview=${preview.id})"
    }

    data object Ended : OpenResult

    data object Unknown : OpenResult
}

/**
 * Live previews, put together: the registry of slots, the tickets and cookies, one proxy listener per slot, the
 * watcher that follows ports and opens previews on request, and the idle end (ADR 0015, ADR 0017). Built only when
 * `RAFIQ_PREVIEW_SLOTS` is set. Building it binds every slot's local port, and they stay bound until [stop]. A slot
 * whose port cannot be bound is skipped with a warning, so [slots] may hold fewer than the settings name, or none.
 *
 * @param append writes an event to a session's log.
 * @param deviceActive true when the device exists and is not revoked, from the device store, never cached.
 * @param isSignInPort true when a port is the callback port of an open sign-in flow of the session.
 * @param folders the folder each port's process runs in, for its label. None by default.
 */
@Suppress("LongParameterList") // The collaborators the parts need, each from a different part of start-up.
class Previews(
    settings: PreviewSettings,
    ports: SessionPorts,
    append: suspend (sessionId: String, payload: EventPayload) -> Unit,
    deviceActive: suspend (deviceId: String) -> Boolean,
    connections: ConnectionRegistry,
    audit: AuditLog,
    identity: TailscaleIdentityCheck?,
    scope: CoroutineScope,
    isSignInPort: suspend (sessionId: String, port: Int) -> Boolean = { _, _ -> false },
    limits: ProxyLimits = ProxyLimits(),
    folders: PortFolders = PortFolders.NONE,
    private val now: () -> Long = System::currentTimeMillis,
    log: (String) -> Unit = { logger.info(it) },
    warn: (String) -> Unit = { logger.warn(it) },
    dispatcher: CoroutineDispatcher = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher(),
) {
    private val host = requireNotNull(settings.host) { "Previews need ${PreviewSettings.HOST}." }

    /** Tickets and cookies. */
    val tickets = PreviewTickets(now)

    /** The slot listeners. */
    val proxy: PreviewProxy =
        PreviewProxy(
            tickets = tickets,
            ports = ports,
            deviceActive = deviceActive,
            connections = connections,
            audit = audit,
            identity = identity,
            onPortLost = { id -> watcher.portLost(id) },
            scope = scope,
            host = host,
            limits = limits,
            dispatcher = dispatcher,
            now = now,
            log = log,
        )

    /** The slots whose local port is bound and served. Only these ever hold a preview. */
    val slots: List<PreviewSlot> = proxy.bind(settings.slots, warn)

    /** Which previews are open. */
    val registry = PreviewRegistry(slots, host)

    /** Follows ports as they come and go, opens previews when asked, and ends them. */
    val watcher: PreviewWatcher = PreviewWatcher(ports, registry, tickets, proxy, append, isSignInPort, log, folders)

    /** Ends previews with no request for 15 minutes. */
    val idleEnd = PreviewIdleEnd(registry::all, proxy::lastUsedAt, { watcher.close(it) }, now)

    /** Starts watching the sessions in [liveSessions], and ending idle previews. */
    fun start(
        scope: CoroutineScope,
        liveSessions: Flow<Set<String>>,
    ): Job =
        scope.launch {
            watcher.start(this, liveSessions)
            idleEnd.start(this)
        }

    /** Opens a preview of [port] for [sessionId], when your phone asks. See [PreviewWatcher.request]. */
    suspend fun request(
        sessionId: String,
        port: Int,
    ): PortRequest = watcher.request(sessionId, port)

    /** Ends [previewId] now. False when it was not open. */
    suspend fun close(previewId: String): Boolean = watcher.close(previewId)

    /** When [preview] last had a request, or opened, for the list of previews that hold the slots. */
    fun lastUsedAt(preview: Preview): Long = proxy.lastUsedAt(preview.id) ?: now()

    /** Ends every preview and closes every listener, when the bridge stops. */
    suspend fun stop() {
        watcher.stop()
        proxy.closeAll()
    }

    /**
     * A fresh ticket for [deviceId] into [previewId], as the URL the app loads. The ticket lands on [path], which the
     * caller has already passed through [PreviewPath.accept].
     */
    fun open(
        previewId: String,
        deviceId: String,
        path: String = PreviewPath.ROOT,
    ): OpenResult =
        when (val found = registry.lookup(previewId)) {
            PreviewLookup.Unknown -> {
                OpenResult.Unknown
            }

            PreviewLookup.Ended -> {
                OpenResult.Ended
            }

            is PreviewLookup.Open -> {
                val ticket = tickets.issue(found.preview.id, deviceId, path)
                val url = "${found.preview.origin}${PreviewProxy.ENTER_PATH}?ticket=${ticket.value}"
                OpenResult.Opened(found.preview, PreviewOpenResponse(url, ticket.expiresAtMs))
            }
        }

    companion object {
        private val logger = LoggerFactory.getLogger(Previews::class.java)

        /**
         * The sessions that have a live process right now, looked at every [every]: those of [sessionIds] whose
         * [roots] are not empty. A session without one is not watched, so no tool runs for it. It asks
         * [SessionRoots.recent], so the watch of a session that follows reuses the same answer.
         */
        fun liveSessions(
            sessionIds: suspend () -> List<String>,
            roots: SessionRoots,
            every: Duration = SessionPorts.POLL_INTERVAL,
        ): Flow<Set<String>> =
            flow {
                while (true) {
                    emit(sessionIds().filter { roots.recent(it).isNotEmpty() }.toSet())
                    delay(every)
                }
            }.distinctUntilChanged()

        /**
         * Appends `preview_ended` for every preview [openInLog] lists, at start-up: the proxies that served them did
         * not survive the restart. Run it whether previews are on or not, so turning them off ends old cards too.
         * The ids are remembered in [registry], when there is one, so opening one answers "ended".
         */
        suspend fun endLeftovers(
            openInLog: suspend () -> List<Pair<String, String>>,
            append: suspend (sessionId: String, payload: EventPayload) -> Unit,
            registry: PreviewRegistry?,
        ) {
            for ((sessionId, previewId) in openInLog()) {
                append(sessionId, EventPayload.PreviewEnded(previewId))
                registry?.markEnded(previewId)
            }
        }
    }
}
