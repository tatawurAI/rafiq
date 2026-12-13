package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Feeds the timeline's [scroll] rule from [listState]: your own scrolls, and size changes that are not yours.
 * Returns true once the list has sat above its bottom for a moment.
 */
@Composable
internal fun trackBottom(
    listState: LazyListState,
    scroll: TimelineScroll,
): State<Boolean> {
    FollowWhileAtBottom(listState, scroll::userSettled)
    StayAtBottom(listState, scroll::resized)
    return offBottom(listState)
}

/**
 * Decides whether the list follows new content. Only your own scrolling changes it: when a drag
 * and its fling settle, the list follows again if they ended at the bottom. Scrolls the screen
 * makes itself never turn following off.
 */
@Composable
private fun FollowWhileAtBottom(
    listState: LazyListState,
    onFollowChange: (Boolean) -> Unit,
) {
    var dragged by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions
            .filterIsInstance<DragInteraction.Start>()
            .collect { dragged = true }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .filter { inProgress -> !inProgress && dragged }
            .collect {
                dragged = false
                onFollowChange(!listState.canScrollForward)
            }
    }
}

/**
 * Tells [onResized] whether the list is at its bottom each time the list's height, its item count or its last
 * item's height changes while you are not scrolling it: the keyboard opening, a fold, a new item or a message that
 * grew. A card higher up that you open does not count, so the list does not jump away from it.
 */
@Composable
private fun StayAtBottom(
    listState: LazyListState,
    onResized: (Boolean) -> Unit,
) {
    LaunchedEffect(listState) {
        var last: ListShape? = null
        snapshotFlow { ListShape.of(listState) }
            .distinctUntilChanged()
            .collect { shape ->
                val before = last
                last = shape
                if (before != null && shape.movesTheBottom(before) && !listState.isScrollInProgress) {
                    onResized(!listState.canScrollForward)
                }
            }
    }
}

/**
 * What decides whether the bottom of the list moved: its height, its item count, and the height of its last item
 * while that item is on screen.
 */
internal data class ListShape(
    val viewportHeight: Int,
    val itemCount: Int,
    val lastItemHeight: Int?,
) {
    /**
     * True when the change from [before] can leave a following list above its bottom. A last item that went off
     * screen while nothing else changed was pushed down by a card above it that you opened, and does not count.
     */
    fun movesTheBottom(before: ListShape): Boolean =
        viewportHeight != before.viewportHeight ||
            itemCount != before.itemCount ||
            (lastItemHeight != null && lastItemHeight != before.lastItemHeight)

    companion object {
        fun of(listState: LazyListState): ListShape {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == info.totalItemsCount - 1 }
            return ListShape(info.viewportSize.height, info.totalItemsCount, last?.size)
        }
    }
}

/**
 * True once the list has sat above its bottom for a moment, so the jump button does not flash while the list
 * catches up with a message that grows.
 */
@Composable
private fun offBottom(listState: LazyListState): State<Boolean> =
    produceState(false, listState) {
        snapshotFlow { listState.canScrollForward }
            .distinctUntilChanged()
            .collectLatest { above ->
                if (above) delay(OFF_BOTTOM_MS)
                value = above
            }
    }

private const val OFF_BOTTOM_MS = 400L

/**
 * Scrolls to the end, then keeps the list there for a moment while rows settle: an image that loads or a message
 * that lays out late can grow a row above the last one and push the bottom down. Your own scroll ends it at once.
 */
internal suspend fun LazyListState.settleAtEnd(lastIndex: () -> Int) {
    scrollToEnd(lastIndex())
    withTimeoutOrNull(END_SETTLE_MS) {
        var step = EndSettle.KEEP
        while (step != EndSettle.DONE) {
            withFrameNanos { }
            step = EndSettle.next(userScrolling = isScrollInProgress, aboveBottom = canScrollForward)
            if (step == EndSettle.SCROLL) scrollToEnd(lastIndex())
        }
    }
}

/** One frame of [settleAtEnd]: stop for your own scroll, scroll again if the bottom moved, or keep watching. */
internal enum class EndSettle {
    KEEP,
    SCROLL,
    DONE,
    ;

    companion object {
        fun next(
            userScrolling: Boolean,
            aboveBottom: Boolean,
        ): EndSettle =
            when {
                userScrolling -> DONE
                aboveBottom -> SCROLL
                else -> KEEP
            }
    }
}

private const val END_SETTLE_MS = 1_500L

internal suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    if (lastIndex < 0) return
    // An offset past the item's height clamps to the end, so a tall last message shows its bottom.
    scrollToItem(lastIndex, Int.MAX_VALUE)
}

/**
 * Brings the row that shows [target] into view, such as the card of an approval you chose to jump to, then tells
 * [onDone]. A step inside a group brings the group.
 */
@Composable
internal fun ScrollToKey(
    target: String?,
    rows: List<TimelineRow>,
    listState: LazyListState,
    scroll: TimelineScroll,
    onDone: () -> Unit,
) {
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        val index = rows.indexOfFirst { it.shows(target) }
        if (index >= 0) {
            scroll.jumpedAway()
            listState.animateScrollToItem(index)
        }
        onDone()
    }
}
