package ai.tatawur.rafiq.ui.navigation

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopIfCurrentTest {
    @Test
    fun a_browser_on_top_closes_itself() {
        assertTrue(isOwnEntryOnTop(currentEntryId = "browser", ownEntryId = "browser"))
    }

    // You pressed back while "Delivered" showed: the session is on top now, and it must stay.
    @Test
    fun a_browser_already_left_does_not_pop_the_screen_below() {
        assertFalse(isOwnEntryOnTop(currentEntryId = "session", ownEntryId = "browser"))
        assertFalse(isOwnEntryOnTop(currentEntryId = null, ownEntryId = "browser"))
    }
}
