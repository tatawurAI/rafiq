package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.sessions.TMUX_SESSION_PREFIX
import ai.tatawur.rafiq.bridge.sessions.isTmuxSessionId
import ai.tatawur.rafiq.bridge.tmux.TerminalGate
import ai.tatawur.rafiq.bridge.tmux.TmuxException

/**
 * The roots of the bridge's sessions. An ACP session's root is the agent adapter the bridge started. A tmux session's
 * roots are the pane pids of every pane in it, and only while the session is on the allow-list of ADR 0013: for any
 * other tmux session no tmux command runs and the answer is empty.
 *
 * @param agentProcessId the running agent's pid for a session, such as
 *   [ai.tatawur.rafiq.bridge.sessions.SessionManager.agentProcessId].
 * @param tmux the tmux gate, or null when the bridge has no tmux sessions.
 */
class BridgeSessionRoots(
    private val agentProcessId: (sessionId: String) -> Long?,
    private val tmux: TerminalGate?,
) : SessionRoots {
    override suspend fun of(sessionId: String): Set<Long> =
        if (isTmuxSessionId(sessionId)) {
            tmuxRoots(sessionId.removePrefix(TMUX_SESSION_PREFIX))
        } else {
            setOfNotNull(agentProcessId(sessionId))
        }

    private suspend fun tmuxRoots(name: String): Set<Long> {
        val gate = tmux ?: return emptySet()
        if (!gate.settings.allows(name)) return emptySet()
        return try {
            // The exact name, never a prefix: tmux would match `=name` the same way.
            gate.server
                .panes()
                .filter { it.sessionName == name }
                .map { it.panePid.toLong() }
                .toSet()
        } catch (_: TmuxException) {
            // No answer from tmux is no live process this time. The next poll asks again.
            emptySet()
        }
    }
}
