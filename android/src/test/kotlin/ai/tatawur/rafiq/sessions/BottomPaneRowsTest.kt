package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class BottomPaneRowsTest {
    // Pixels at density 3: padding and composer 216, approval minimum 396, tabs 147.
    private fun rows(
        paneHeightPx: Int,
        hasApproval: Boolean = true,
    ) = bottomPaneRows(
        paneHeightPx = paneHeightPx,
        heights = BottomPaneHeights(fixedPx = 216, approvalMinPx = 396, tabsPx = 147),
        hasApproval = hasApproval,
        wantsTabs = true,
    )

    @Test
    fun a_pane_with_room_for_the_approval_and_the_tabs_keeps_the_tabs() {
        assertEquals(BottomPaneRows(tabs = true, quickReplies = false), rows(216 + 396 + 147))
    }

    @Test
    fun the_tabs_give_way_when_the_approval_would_drop_below_its_minimum() {
        assertEquals(BottomPaneRows(tabs = false, quickReplies = false), rows(216 + 396 + 146))
    }

    @Test
    fun a_pane_too_short_for_the_approval_shows_neither_row() {
        assertEquals(BottomPaneRows(tabs = false, quickReplies = false), rows(300))
    }

    @Test
    fun with_no_approval_waiting_a_short_pane_keeps_its_rows() {
        assertEquals(BottomPaneRows(tabs = true, quickReplies = true), rows(400, hasApproval = false))
    }
}
