package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.tmux.TerminalGate
import ai.tatawur.rafiq.bridge.tmux.TerminalSettings
import ai.tatawur.rafiq.bridge.tmux.TestTmux
import ai.tatawur.rafiq.bridge.tmux.TmuxServer
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class BridgeSessionRootsTest {
    @Test
    fun an_acp_session_is_rooted_at_its_agent_process_and_has_none_once_it_exited() =
        runBlocking {
            val running = mapOf("ses_1" to 4242L)
            val roots = BridgeSessionRoots(agentProcessId = { running[it] }, tmux = null)

            assertEquals(setOf(4242L), roots.of("ses_1"))
            assertEquals(emptySet(), roots.of("ses_2"))
        }

    @Test
    fun an_allowed_tmux_session_is_rooted_at_its_panes_and_another_one_has_no_roots() =
        runBlocking {
            TestTmux().use { tmux ->
                tmux.newSession("weather-app")
                tmux.tmux("split-window", "-t", "=weather-app:", "cat")
                tmux.newSession("weather-app-old")
                tmux.newSession("docs-site")
                val gate =
                    TerminalGate(
                        TerminalSettings(enabled = true, sessions = setOf("weather-app", "weather-app-old")),
                        TmuxServer(tmux.socket),
                    )
                val roots = BridgeSessionRoots(agentProcessId = { null }, tmux = gate)
                val panePids =
                    tmux
                        .tmux("list-panes", "-s", "-t", "=weather-app", "-F", "#{pane_pid}")
                        .lines()
                        .filter(String::isNotBlank)
                        .map(String::toLong)
                        .toSet()

                assertEquals(2, panePids.size)
                assertEquals(panePids, roots.of("tmux-weather-app"))
                assertEquals(emptySet(), roots.of("tmux-docs-site"), "a session not on the allow-list")
                assertEquals(emptySet(), roots.of("tmux-gone"))
            }
        }
}
