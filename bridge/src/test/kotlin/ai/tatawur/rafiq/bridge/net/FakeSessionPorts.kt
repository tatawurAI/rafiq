package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import java.net.InetAddress

/**
 * A [SessionPorts] for tests of the sign-in relay and previews. A test says which ports each session owns with
 * [listen] and [stop], and which ports another process holds with [listenElsewhere]. [watch] reflects every change
 * at once, with no two-poll delay, so a test drives the lifecycle step by step.
 *
 * It applies the same [SessionPorts.MIN_PORT] and reserved-port rules as the real one, so a test of a gate that
 * relies on them sees the real answer.
 */
class FakeSessionPorts(
    /** Rafiq's own ports: the bridge, the preview slots, the hook channel. Never eligible. */
    var reserved: Set<Int> = emptySet(),
) : SessionPorts {
    private val owned = MutableStateFlow<Map<String, Map<Int, SessionPort>>>(emptyMap())
    private val elsewhere = mutableSetOf<Int>()

    /** Sessions for which listeners cannot be listed, as on a machine with no `lsof` and no `ss`. */
    val unknown = mutableSetOf<String>()

    /** Every session and port [check] was asked about, in order, so a test can prove a gate looked again. */
    val checks = mutableListOf<Pair<String, Int>>()

    /** How many times a watch of each session started. */
    val watchStarts = mutableMapOf<String, Int>()

    // How many times the watches of each session were ended by [endWatch].
    private val endings = MutableStateFlow<Map<String, Int>>(emptyMap())

    override var listable: Boolean = true

    /** Every watch of [sessionId] running now ends, as when a listing tool keeps failing. Later watches run. */
    fun endWatch(sessionId: String) {
        endings.value = endings.value + (sessionId to (endings.value[sessionId] ?: 0) + 1)
    }

    /** A process of [sessionId] starts listening on [port] on `127.0.0.1`. */
    fun listen(
        sessionId: String,
        port: Int,
        pid: Long = DEFAULT_PID,
        command: String = "node",
        address: InetAddress = LOOPBACK_V4,
    ) {
        owned.value =
            owned.value + (sessionId to (portsOf(sessionId) + (port to SessionPort(port, pid, command, address))))
    }

    /** The session's process on [port] stops listening. */
    fun stop(
        sessionId: String,
        port: Int,
    ) {
        owned.value = owned.value + (sessionId to (portsOf(sessionId) - port))
    }

    /** A process outside every session listens on [port], as a database or another user's service would. */
    fun listenElsewhere(port: Int) {
        elsewhere += port
    }

    override suspend fun ports(sessionId: String): List<SessionPort> =
        if (sessionId in unknown) emptyList() else visible(sessionId, portsOf(sessionId))

    override suspend fun check(
        sessionId: String,
        port: Int,
    ): PortCheck {
        checks += sessionId to port
        val mine = portsOf(sessionId)[port]
        return when {
            port < SessionPorts.MIN_PORT || port in reserved -> PortCheck.Reserved
            sessionId in unknown -> PortCheck.Unknown
            port in elsewhere -> PortCheck.NotInSession
            mine != null -> PortCheck.Eligible(mine)
            owned.value.any { (other, ports) -> other != sessionId && port in ports } -> PortCheck.NotInSession
            else -> PortCheck.NotListening
        }
    }

    override fun watch(sessionId: String): Flow<List<SessionPort>> =
        flow {
            watchStarts[sessionId] = (watchStarts[sessionId] ?: 0) + 1
            val endedBefore = endings.value[sessionId] ?: 0
            emitAll(
                combine(owned, endings) { all, ends ->
                    all[sessionId].orEmpty().takeIf { (ends[sessionId] ?: 0) == endedBefore }
                }.takeWhile { it != null }
                    .filterNotNull()
                    .map { visible(sessionId, it) }
                    .distinctUntilChanged(),
            )
        }

    private fun portsOf(sessionId: String): Map<Int, SessionPort> = owned.value[sessionId].orEmpty()

    private fun visible(
        sessionId: String,
        ports: Map<Int, SessionPort>,
    ): List<SessionPort> =
        if (sessionId in unknown) {
            emptyList()
        } else {
            ports.values
                .filter { it.port >= SessionPorts.MIN_PORT && it.port !in reserved && it.port !in elsewhere }
                .sortedBy { it.port }
        }

    companion object {
        /** The pid [listen] uses when a test does not care. */
        const val DEFAULT_PID = 4242L

        /** `127.0.0.1`, built from bytes so nothing is resolved. */
        val LOOPBACK_V4: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
