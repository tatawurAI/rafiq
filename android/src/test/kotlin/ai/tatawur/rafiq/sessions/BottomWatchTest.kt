package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.ui.unit.IntSize
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class BottomWatchTest {
    private val scroll = TimelineScroll(clock = { 0L })
    private val watch = BottomWatch(scroll)
    private val atBottom = ListShape(viewportHeight = 1600, itemCount = 12, lastItemHeight = 300, lastItemEnd = 1600)

    // A message that arrives while a scroll runs, here long after the last scroll to the end, must be followed once
    // the scroll ends. Compared only with the shape the scroll ended in, it would look like nothing changed.
    @Test
    fun a_new_item_that_arrives_during_a_scroll_is_followed_when_it_ends() {
        watch.seen(atBottom, scrolling = false, atBottom = true)
        val grown = atBottom.copy(itemCount = 13, lastItemHeight = null, lastItemEnd = null)

        watch.seen(grown, scrolling = true, atBottom = false)
        watch.seen(grown, scrolling = false, atBottom = false)

        assertEquals(1, scroll.endRequest)
    }

    @Test
    fun a_scroll_that_ends_with_nothing_moved_asks_for_nothing() {
        watch.seen(atBottom, scrolling = false, atBottom = true)

        watch.seen(atBottom.copy(lastItemEnd = 1500), scrolling = true, atBottom = false)
        watch.seen(atBottom, scrolling = false, atBottom = true)

        assertEquals(0, scroll.endRequest)
    }

    @Test
    fun the_shape_reads_the_last_item_only_while_it_is_on_screen() {
        val onScreen = layout(Item(index = 8, offset = 600, size = 700), Item(index = 9, offset = 1300, size = 600))
        val offScreen = layout(Item(index = 7, offset = 0, size = 900), Item(index = 8, offset = 900, size = 1100))

        assertEquals(ListShape(1948, 10, lastItemHeight = 600, lastItemEnd = 1900), ListShape.of(onScreen))
        assertEquals(ListShape(1948, 10, lastItemHeight = null, lastItemEnd = null), ListShape.of(offScreen))
    }

    private fun layout(vararg items: LazyListItemInfo): LazyListLayoutInfo =
        object : LazyListLayoutInfo {
            override val visibleItemsInfo = items.toList()
            override val totalItemsCount = 10
            override val viewportStartOffset = 0
            override val viewportEndOffset = 1948
            override val viewportSize = IntSize(1080, 1948)
        }

    private class Item(
        override val index: Int,
        override val offset: Int,
        override val size: Int,
    ) : LazyListItemInfo {
        override val key: Any = index
    }
}
