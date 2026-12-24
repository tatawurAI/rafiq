package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.sessions.YourScroll.Change.SETTLED
import ai.tatawur.rafiq.sessions.YourScroll.Change.STARTED
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class YourScrollTest {
    // Seen in review: a mouse wheel, a keyboard or TalkBack moves the list with no drag, so a reply that streamed kept
    // pulling the list back down from under you.
    @Test
    fun a_scroll_with_no_drag_counts_as_yours_and_settles_when_the_list_stops() {
        val yours = YourScroll()

        assertEquals(STARTED, yours.progress(inProgress = true, screens = false))
        assertEquals(SETTLED, yours.progress(inProgress = false, screens = false))
    }

    @Test
    fun the_screens_own_scroll_is_not_yours() {
        val yours = YourScroll()

        assertNull(yours.progress(inProgress = true, screens = true))
        assertNull(yours.progress(inProgress = false, screens = false))
    }

    @Test
    fun a_drag_that_cuts_off_the_screens_scroll_is_yours() {
        val yours = YourScroll()
        yours.progress(inProgress = true, screens = true)

        assertEquals(STARTED, yours.dragStarted())
        assertNull(yours.progress(inProgress = true, screens = false), "already told")
        assertEquals(SETTLED, yours.progress(inProgress = false, screens = false))
    }
}
