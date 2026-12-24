package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettledAtBottomTest {
    @Test
    fun a_scroll_that_stops_at_the_bottom_is_at_the_bottom() {
        assertTrue(listEndingBelowTheViewportBy(0).settledAtBottom(SLACK_PX))
    }

    // Seen on the phone: a drag you ended at the bottom while a reply streamed settled a few pixels short, half the
    // time, and the list stopped following.
    @Test
    fun a_scroll_that_stops_a_few_pixels_short_still_counts_as_at_the_bottom() {
        assertTrue(listEndingBelowTheViewportBy(8).settledAtBottom(SLACK_PX))
        assertTrue(listEndingBelowTheViewportBy(SLACK_PX).settledAtBottom(SLACK_PX))
    }

    @Test
    fun a_scroll_that_stops_further_up_does_not() {
        assertFalse(listEndingBelowTheViewportBy(SLACK_PX + 1).settledAtBottom(SLACK_PX))
        assertFalse(
            FakeLayout(items = listOf(Item(index = 3, offset = 0, size = 900)), total = 10).settledAtBottom(SLACK_PX),
        )
    }

    @Test
    fun an_empty_list_is_at_its_bottom() {
        assertTrue(FakeLayout(items = emptyList(), total = 0).settledAtBottom(SLACK_PX))
    }

    @Test
    fun a_drag_that_stops_just_short_is_at_the_bottom_and_taken_the_rest_of_the_way() {
        assertEquals(
            Settled(atBottom = true, shortOfBottom = true),
            settledAt(byDrag = true, aboveBottom = true, nearBottom = true),
        )
    }

    // A mouse wheel or trackpad scrolls in small steps. One that stopped a line above the bottom on purpose must not
    // count as at the bottom and be pulled back down.
    @Test
    fun a_scroll_with_no_drag_counts_only_exactly_at_the_bottom() {
        assertEquals(
            Settled(atBottom = false, shortOfBottom = false),
            settledAt(byDrag = false, aboveBottom = true, nearBottom = true),
        )
        assertEquals(
            Settled(atBottom = true, shortOfBottom = false),
            settledAt(byDrag = false, aboveBottom = false, nearBottom = true),
        )
    }

    /** A list of 10 items whose last ends [gap] pixels below the viewport, past the padding under it. */
    private fun listEndingBelowTheViewportBy(gap: Int): LazyListLayoutInfo =
        FakeLayout(
            items = listOf(Item(index = 8, offset = 600, size = 700), Item(index = 9, offset = 1300 + gap, size = 600)),
            total = 10,
        )

    private class Item(
        override val index: Int,
        override val offset: Int,
        override val size: Int,
    ) : LazyListItemInfo {
        override val key: Any = index
    }

    private class FakeLayout(
        items: List<LazyListItemInfo>,
        total: Int,
    ) : LazyListLayoutInfo {
        override val visibleItemsInfo = items
        override val totalItemsCount = total
        override val viewportStartOffset = 0
        override val viewportEndOffset = VIEWPORT_END
        override val afterContentPadding = PADDING
    }

    private companion object {
        const val SLACK_PX = 63
        const val PADDING = 48

        // Items end at 1900 when the list is at its bottom: the viewport end less the padding under the last item.
        const val VIEWPORT_END = 1948
    }
}
