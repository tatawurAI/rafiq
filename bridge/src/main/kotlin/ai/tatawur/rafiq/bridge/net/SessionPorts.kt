package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.flow.Flow
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Which TCP ports the processes of a session listen on, for the sign-in relay and for live previews. Both features
 * ask this one component, so they cannot disagree about what a session owns. See ADR 0015, "Shared parts".
 *
 * A session's processes are every descendant of its roots ([SessionRoots]) in one process-table snapshot. A port
 * is **eligible** for a session when all of these hold:
 *
 * - it is at least [MIN_PORT];
 * - it is not one of Rafiq's own: the bridge port, a preview slot port or a port of the hook channel;
 * - at least one listener on it is bound to `127.0.0.1`, `::1`, `0.0.0.0` or `::`;
 * - every listener on it that is bound to one of those addresses belongs to a process in the session's tree. A
 *   listener whose owner the bridge cannot see counts as someone else's.
 *
 * Nothing here sends a byte to a port. Detection is by listing listeners only.
 */
interface SessionPorts {
    /** The session's eligible ports right now, from a fresh look. Empty when the session has no live process. */
    suspend fun ports(sessionId: String): List<SessionPort>

    /** Whether [port] is eligible for the session right now, from a fresh look, and if not, why. */
    suspend fun check(
        sessionId: String,
        port: Int,
    ): PortCheck

    /**
     * The session's eligible ports, looked at every [POLL_INTERVAL] while collected. A port joins the list once it
     * was seen in two polls in a row, and leaves once it was missing from two polls in a row. Emits the first list
     * after the second poll and then only on a change. Ends without a value when listeners cannot be listed on
     * this machine.
     */
    fun watch(sessionId: String): Flow<List<SessionPort>>

    /**
     * False once this machine turned out to have no way to list listeners, which no retry changes. A watch that ends
     * while this is true is not worth starting again.
     */
    val listable: Boolean get() = true

    companion object {
        /** Ports below this need privileges and are never a session's. */
        const val MIN_PORT = 1024

        /** How often [watch] looks. Fast enough for a person, cheap enough to run while a session lives. */
        val POLL_INTERVAL: Duration = 2.seconds
    }
}

/**
 * An eligible port of a session.
 *
 * @property pid the process that listens on it. When several do, the one with the lowest pid.
 * @property command that process's name from the process table. Untrusted: a preview label must be cleaned first.
 * @property address the loopback address to connect to, as a literal: `127.0.0.1` when the port is bound on IPv4,
 *   otherwise `::1`. Connect to this, never to a name.
 */
data class SessionPort(
    val port: Int,
    val pid: Long,
    val command: String,
    val address: InetAddress,
)

/** The answer of [SessionPorts.check]. Everything but [Eligible] means "do not connect". */
sealed interface PortCheck {
    /** The port is the session's. */
    data class Eligible(
        val port: SessionPort,
    ) : PortCheck

    /** Below [SessionPorts.MIN_PORT], or one of Rafiq's own ports. */
    data object Reserved : PortCheck

    /** No loopback or any-address listener is on the port. */
    data object NotListening : PortCheck

    /** A listener on the port belongs to a process outside the session's tree, or to one the bridge cannot see. */
    data object NotInSession : PortCheck

    /**
     * The bridge cannot tell: the session has no live process or is not allowed, or listeners cannot be listed on
     * this machine.
     */
    data object Unknown : PortCheck
}

/**
 * The root processes of a session. For an ACP session, the agent adapter the bridge started. For a tmux session on
 * the allow-list of ADR 0013, the pid of every pane. Empty for a session that has no live process, and for a tmux
 * session that is not allowed, which then has no ports at all.
 */
fun interface SessionRoots {
    /** The root pids of [sessionId] right now. */
    suspend fun of(sessionId: String): Set<Long>

    /**
     * The root pids of [sessionId] as of at most about a second ago, for polling: one answer may serve every session
     * and every poller of that second. [of] by default.
     */
    suspend fun recent(sessionId: String): Set<Long> = of(sessionId)
}
