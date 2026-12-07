package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class BottomPaneRowsTest {
    // Pixels at density 3: padding and composer 216, approval minimum 396, tabs 147, quick replies 156.
    private fun rows(
        paneHeightPx: Int,
        hasApproval: Boolean = true,
    ) = bottomPaneRows(
        paneHeightPx = paneHeightPx,
        heights = BottomPaneHeights(fixedPx = 216, approvalMinPx = 396, tabsPx = 147, quickRepliesPx = 156),
        hasApproval = hasApproval,
        wantsTabs = true,
        wantsQuickReplies = true,
    )

    @Test
    fun a_tall_pane_keeps_every_row_with_the_approval() {
        assertEquals(BottomPaneRows(tabs = true, quickReplies = true), rows(216 + 396 + 147 + 156))
    }

    @Test
    fun the_tabs_go_first_when_the_approval_would_drop_below_its_minimum() {
        assertEquals(BottomPaneRows(tabs = false, quickReplies = true), rows(216 + 396 + 156))
    }

    @Test
    fun the_quick_replies_go_next_so_the_approval_keeps_its_buttons() {
        assertEquals(BottomPaneRows(tabs = false, quickReplies = false), rows(216 + 396 + 100))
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
