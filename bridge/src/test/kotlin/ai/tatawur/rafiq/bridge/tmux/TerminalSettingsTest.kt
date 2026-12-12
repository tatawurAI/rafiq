package ai.tatawur.rafiq.bridge.tmux

import ai.tatawur.rafiq.bridge.BridgeConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalSettingsTest {
    private fun settings(
        vararg vars: Pair<String, String>,
        bind: String = "127.0.0.1",
    ) = TerminalSettings.fromEnvironment(mapOf(*vars)::get, bind)

    private fun message(block: () -> Unit) = assertFailsWith<IllegalArgumentException> { block() }.message.orEmpty()

    @Test
    fun terminal_is_off_by_default_and_lists_nothing() {
        val off = settings()

        assertFalse(off.enabled)
        assertFalse(off.allows("weather-app"))
        // Naming sessions is not enough: the switch is separate.
        assertFalse(settings("RAFIQ_TMUX_SESSIONS" to "weather-app").allows("weather-app"))
    }

    @Test
    fun a_name_with_a_semicolon_a_star_or_a_space_is_rejected_and_the_message_names_the_variable() {
        for (bad in listOf("weather;app", "weather app", "a,b;c", "../x", "weather-*", "*,dev", "**")) {
            val text = message { settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to bad) }
            assertTrue("RAFIQ_TMUX_SESSIONS" in text, "$bad: $text")
        }
    }

    @Test
    fun only_exactly_the_listed_names_are_allowed() {
        val on = settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "weather-app, docs-site")

        assertTrue(on.allows("weather-app"))
        assertTrue(on.allows("docs-site"))
        assertFalse(on.allows("weather-app-2"))
        assertFalse(on.allows("weather"))
    }

    @Test
    fun the_wildcard_lists_every_well_formed_session_but_never_the_bridges_own_views() {
        val all = settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "*")

        assertTrue(all.allows("weather-app"))
        assertTrue(all.allows("started-later"))
        assertFalse(all.allows("rafiq-view-0a1b2c-0a1b2c3d"))
        // A name the bridge could not pass to tmux safely stays hidden.
        assertFalse(all.allows("weather app"))
        assertFalse(all.allows("weather;app"))
        assertFalse(all.allows(""))
    }

    @Test
    fun the_wildcard_still_needs_the_switch() {
        val off = settings("RAFIQ_TMUX_SESSIONS" to "*")

        assertFalse(off.enabled)
        assertFalse(off.allows("weather-app"))
    }

    @Test
    fun under_the_wildcard_a_plain_shell_opens_only_when_shells_are_granted_too() {
        val agentsOnly = settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "*")
        assertTrue(agentsOnly.access("weather-app", agentDetected = true).terminal)
        assertFalse(agentsOnly.access("scratch", agentDetected = false).terminal)
        assertTrue(agentsOnly.access("scratch", agentDetected = false).listed)

        val named =
            settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "*", "RAFIQ_TERMINAL_SHELLS" to "scratch")
        assertTrue(named.access("scratch", agentDetected = false).terminal)
        assertFalse(named.access("other", agentDetected = false).terminal)

        val shells = settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "*", "RAFIQ_TERMINAL_SHELLS" to "*")
        assertTrue(shells.access("scratch", agentDetected = false).terminal)
        assertFalse(shells.access("rafiq-view-0a1b2c-0a1b2c3d", agentDetected = false).terminal)
    }

    @Test
    fun all_shells_with_named_sessions_opens_only_the_named_ones() {
        val on =
            settings("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "weather-app", "RAFIQ_TERMINAL_SHELLS" to "*")

        assertTrue(on.access("weather-app", agentDetected = false).terminal)
        assertFalse(on.access("docs-site", agentDetected = false).terminal)
    }

    @Test
    fun the_wildcard_for_chat_only_never_opens_terminal() {
        val chat = settings("RAFIQ_TMUX" to "1", "RAFIQ_TMUX_SESSIONS" to "*", "RAFIQ_TERMINAL_SHELLS" to "*")

        assertTrue(chat.access("scratch", agentDetected = false).listed)
        assertFalse(chat.access("scratch", agentDetected = false).terminal)
    }

    @Test
    fun terminal_on_with_no_session_named_refuses_to_start() {
        assertTrue("RAFIQ_TMUX_SESSIONS" in message { settings("RAFIQ_TERMINAL" to "1") })
    }

    @Test
    fun a_bad_socket_name_fails_the_start_and_names_the_variable() {
        assertTrue("RAFIQ_TMUX_SOCKET" in message { settings("RAFIQ_TMUX_SOCKET" to "/tmp/x; rm") })
        assertEquals("work", settings("RAFIQ_TMUX_SOCKET" to "work").socket)
    }

    @Test
    fun a_non_loopback_bind_is_refused_unless_the_override_is_set() {
        val on = arrayOf("RAFIQ_TERMINAL" to "1", "RAFIQ_TMUX_SESSIONS" to "weather-app")

        for (bind in listOf("0.0.0.0", "100.64.0.1", "192.168.1.5", "box.example.ts.net", "::")) {
            assertTrue("RAFIQ_BIND_ADDRESS" in message { settings(*on, bind = bind) }, bind)
        }
        for (bind in listOf("127.0.0.1", "localhost", "127.1.2.3", "::1", "[::1]")) {
            assertTrue(settings(*on, bind = bind).enabled, bind)
        }
        assertTrue(settings(*on, "RAFIQ_TERMINAL_ALLOW_NON_LOOPBACK" to "1", bind = "100.64.0.1").enabled)
    }

    @Test
    fun the_bridge_config_carries_the_gate_and_refuses_the_bad_bind_at_load() {
        val env =
            mapOf(
                "RAFIQ_TERMINAL" to "1",
                "RAFIQ_TMUX_SESSIONS" to "weather-app",
                "RAFIQ_BIND_ADDRESS" to "0.0.0.0",
            )

        assertFailsWith<IllegalArgumentException> { BridgeConfig.fromEnvironment(env) }
        assertTrue(BridgeConfig.fromEnvironment(env - "RAFIQ_BIND_ADDRESS").terminal.allows("weather-app"))
    }
}
