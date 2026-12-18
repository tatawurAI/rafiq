package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SessionMenuTest {
    @Test
    fun every_action_lives_in_the_menu_in_a_fixed_order() {
        assertEquals(
            listOf(SessionMenuItem.STOP_THREAD, SessionMenuItem.FILES, SessionMenuItem.PREVIEWS, SessionMenuItem.HOOKS),
            sessionMenuItems(canStopThread = true, hasFiles = true, hasHooks = true, openPorts = 2),
        )
    }

    @Test
    fun previews_show_only_while_the_session_listens_on_a_port() {
        assertEquals(
            listOf(SessionMenuItem.PREVIEWS),
            sessionMenuItems(canStopThread = false, hasFiles = false, hasHooks = false, openPorts = 1),
        )
        assertEquals(
            emptyList(),
            sessionMenuItems(canStopThread = false, hasFiles = false, hasHooks = false, openPorts = 0),
        )
    }

    @Test
    fun stop_shows_only_while_the_thread_works() {
        assertEquals(
            listOf(SessionMenuItem.FILES, SessionMenuItem.HOOKS),
            sessionMenuItems(canStopThread = false, hasFiles = true, hasHooks = true),
        )
    }

    @Test
    fun a_session_with_nothing_to_offer_has_no_menu() {
        assertEquals(emptyList(), sessionMenuItems(canStopThread = false, hasFiles = false, hasHooks = false))
    }

    @Test
    fun an_acp_session_offers_files_without_hooks() {
        assertEquals(
            listOf(SessionMenuItem.FILES),
            sessionMenuItems(canStopThread = false, hasFiles = true, hasHooks = false),
        )
    }
}
