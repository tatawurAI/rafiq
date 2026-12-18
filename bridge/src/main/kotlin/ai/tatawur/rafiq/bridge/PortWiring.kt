package ai.tatawur.rafiq.bridge

import ai.tatawur.rafiq.bridge.auth.AuthFlows
import ai.tatawur.rafiq.bridge.net.ListenerSource
import ai.tatawur.rafiq.bridge.net.ProcessSource
import ai.tatawur.rafiq.bridge.net.PsProcessSource
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.net.SessionRoots
import ai.tatawur.rafiq.bridge.net.SystemSessionPorts
import ai.tatawur.rafiq.bridge.preview.PortFolders
import ai.tatawur.rafiq.bridge.preview.PreviewSettings
import ai.tatawur.rafiq.bridge.preview.Previews
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory

/**
 * The ports a session's own processes listen on, for the sign-in relay and for previews alike, so the two cannot
 * disagree (ADR 0015, "Shared parts"). The bridge port is Rafiq's own, and so is every port of every preview slot,
 * public and local, whether or not the slot could be bound: none of them is ever a session's.
 *
 * @param roots the root processes of each session.
 */
internal fun sessionPortsFor(
    config: BridgeConfig,
    roots: SessionRoots,
    processes: ProcessSource = PsProcessSource(),
    listeners: ListenerSource = ListenerSource.forThisSystem(),
): SessionPorts =
    SystemSessionPorts(
        roots = roots,
        reserved = { setOf(config.port) },
        reservedExtra = { config.previews.reservedPorts },
        processes = processes,
        listeners = listeners,
    )

/**
 * What [startPreviews] needs from the event log.
 *
 * @property openPreviews every preview the log still has open, as session id and preview id.
 * @property openPorts every session whose last `session_ports_changed` lists a port.
 * @property append writes an event to a session's log.
 */
internal class PreviewLog(
    val openPreviews: suspend () -> List<Pair<String, String>>,
    val openPorts: suspend () -> List<String> = { emptyList() },
    val append: suspend (sessionId: String, payload: EventPayload) -> Unit,
)

/**
 * Live previews (ADR 0015): the proxies and the watcher, started, or null with no `RAFIQ_PREVIEW_SLOTS` or with no
 * slot whose port could be bound, which leaves the preview routes out and emits no preview event. Either way, previews
 * a restart left open in the log are ended first, with previews on their ids answer "ended" rather than "unknown",
 * and each session's last list of open ports is cleared.
 *
 * A port that is the callback port of an open sign-in in [signIns] is never a preview.
 *
 * @param sessionIds every session the bridge knows, read on each look, so sessions made later are seen.
 * @param deviceActive true when the device exists and is not revoked, from the device store.
 * @param folders the folder each port's process runs in, for port labels.
 */
@Suppress("LongParameterList") // Start-up pieces previews need, each built in main.
internal suspend fun startPreviews(
    config: BridgeConfig,
    log: PreviewLog,
    sessionIds: suspend () -> List<String>,
    roots: SessionRoots,
    ports: SessionPorts,
    signIns: AuthFlows,
    deviceActive: suspend (deviceId: String) -> Boolean,
    connections: ConnectionRegistry,
    scope: CoroutineScope,
    audit: AuditLog = LoggingAuditLog(),
    folders: PortFolders = PortFolders.forThisSystem(),
): Previews? {
    val previews =
        config.previews.takeIf { it.enabled }?.let { settings ->
            Previews(
                settings = settings,
                ports = ports,
                append = log.append,
                deviceActive = deviceActive,
                connections = connections,
                audit = audit,
                identity = config.tailscaleLogin?.let(::TailscaleIdentityCheck),
                scope = scope,
                isSignInPort = { id, port -> signIns.isCallbackPort(id, port) },
                folders = folders,
            )
        }
    Previews.endLeftovers(log.openPreviews, log.append, previews?.registry)
    // The lists a restart left behind may name ports that are gone. Each session's next list follows from its watch.
    log.openPorts().forEach { log.append(it, EventPayload.SessionPortsChanged(emptyList())) }
    val serving = previews?.takeIf { it.slots.isNotEmpty() }
    if (previews != null && serving == null) {
        LoggerFactory
            .getLogger("ai.tatawur.rafiq.bridge")
            .warn("No slot of ${PreviewSettings.SLOTS} could be bound, so previews are off until the bridge restarts.")
        previews.stop()
    }
    serving?.start(scope, Previews.liveSessions(sessionIds, roots))
    return serving
}
