package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.net.SessionRoots
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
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
 * Live previews, put together: the registry of slots, the tickets and cookies, one proxy listener per slot, and the
 * watcher that opens and ends previews (ADR 0015). Built only when `RAFIQ_PREVIEW_SLOTS` is set. Building it binds
 * every slot's local port, and they stay bound until [stop]. A slot whose port cannot be bound is skipped with a
 * warning, so [slots] may hold fewer than the settings name, or none.
 *
 * @param append writes an event to a session's log.
 * @param deviceActive true when the device exists and is not revoked, from the device store, never cached.
 * @param isSignInPort true when a port is the callback port of an open sign-in flow of the session.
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

    /** Opens and ends previews as ports come and go. */
    val watcher: PreviewWatcher = PreviewWatcher(ports, registry, tickets, proxy, append, isSignInPort, log)

    /** Starts watching the sessions in [liveSessions]. */
    fun start(
        scope: CoroutineScope,
        liveSessions: Flow<Set<String>>,
    ): Job = watcher.start(scope, liveSessions)

    /** Ends every preview and closes every listener, when the bridge stops. */
    suspend fun stop() {
        watcher.stop()
        proxy.closeAll()
    }

    /** A fresh ticket for [deviceId] into [previewId], as the URL the app loads. */
    fun open(
        previewId: String,
        deviceId: String,
    ): OpenResult =
        when (val found = registry.lookup(previewId)) {
            PreviewLookup.Unknown -> {
                OpenResult.Unknown
            }

            PreviewLookup.Ended -> {
                OpenResult.Ended
            }

            is PreviewLookup.Open -> {
                val ticket = tickets.issue(found.preview.id, deviceId)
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
