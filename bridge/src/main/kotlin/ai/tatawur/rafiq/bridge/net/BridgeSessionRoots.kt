package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.sessions.TMUX_SESSION_PREFIX
import ai.tatawur.rafiq.bridge.sessions.isTmuxSessionId
import ai.tatawur.rafiq.bridge.tmux.PaneInfo
import ai.tatawur.rafiq.bridge.tmux.TerminalGate
import ai.tatawur.rafiq.bridge.tmux.TmuxException
import kotlin.time.Duration.Companion.seconds

/**
 * The roots of the bridge's sessions. An ACP session's root is the agent adapter the bridge started. A tmux session's
 * roots are the pane pids of every pane in it, and only while the session is on the allow-list of ADR 0013: for any
 * other tmux session no tmux command runs and the answer is empty.
 *
 * Every tmux session's roots come from one listing of every pane. [recent] shares that listing between the sessions
 * and pollers of about a second, so watching many tmux sessions runs `tmux list-panes` about once a second.
 *
 * @param agentProcessId the running agent's pid for a session, such as
 *   [ai.tatawur.rafiq.bridge.sessions.SessionManager.agentProcessId].
 * @param tmux the tmux gate, or null when the bridge has no tmux sessions.
 * @param nanos a monotonic clock in nanoseconds, for the age of a shared listing.
 */
class BridgeSessionRoots(
    private val agentProcessId: (sessionId: String) -> Long?,
    private val tmux: TerminalGate?,
    nanos: () -> Long = System::nanoTime,
) : SessionRoots {
    private val panes = SharedLook(MAX_AGE, nanos) { listPanes() }

    override suspend fun of(sessionId: String): Set<Long> = roots(sessionId, fresh = true)

    override suspend fun recent(sessionId: String): Set<Long> = roots(sessionId, fresh = false)

    private suspend fun roots(
        sessionId: String,
        fresh: Boolean,
    ): Set<Long> {
        if (!isTmuxSessionId(sessionId)) return setOfNotNull(agentProcessId(sessionId))
        val name = sessionId.removePrefix(TMUX_SESSION_PREFIX)
        val allowed = tmux?.settings?.allows(name) == true
        // The exact name, never a prefix: tmux would match `=name` the same way.
        return if (!allowed) {
            emptySet()
        } else {
            panes
                .get(fresh)
                .filter { it.sessionName == name }
                .map { it.panePid.toLong() }
                .toSet()
        }
    }

    private suspend fun listPanes(): List<PaneInfo> =
        try {
            tmux?.server?.panes().orEmpty()
        } catch (_: TmuxException) {
            // No answer from tmux is no live process this time. The next poll asks again.
            emptyList()
        }

    private companion object {
        val MAX_AGE = 1.seconds
    }
}
