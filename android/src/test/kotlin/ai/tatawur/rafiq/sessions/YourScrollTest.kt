package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.sessions.YourScroll.Change.DRAG_SETTLED
import ai.tatawur.rafiq.sessions.YourScroll.Change.SCROLL_SETTLED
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
        assertEquals(SCROLL_SETTLED, yours.progress(inProgress = false, screens = false))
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
        assertEquals(DRAG_SETTLED, yours.progress(inProgress = false, screens = false))
    }

    @Test
    fun a_drag_that_joins_a_scroll_makes_it_a_drag_and_the_next_scroll_is_not_one() {
        val yours = YourScroll()
        yours.progress(inProgress = true, screens = false)

        assertNull(yours.dragStarted(), "already told")
        assertEquals(DRAG_SETTLED, yours.progress(inProgress = false, screens = false))
        yours.progress(inProgress = true, screens = false)
        assertEquals(SCROLL_SETTLED, yours.progress(inProgress = false, screens = false))
    }
}
