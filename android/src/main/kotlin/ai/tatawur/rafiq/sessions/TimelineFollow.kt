package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListLayoutInfo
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance

/**
 * Feeds the timeline's [scroll] rule from [listState]: your own scrolls, and size changes that are not yours.
 * Returns true once the list has sat above its bottom for a moment.
 */
@Composable
internal fun trackBottom(
    listState: LazyListState,
    scroll: TimelineScroll,
): State<Boolean> {
    FollowWhileAtBottom(listState, scroll)
    StayAtBottom(listState, scroll)
    return offBottom(listState)
}

/**
 * Decides whether the list follows new content. Only your own scrolling changes it, by drag, mouse wheel, keyboard or
 * TalkBack: [TimelineScroll.userStarted] when it starts, and when it and its fling settle, the list follows again if
 * they ended at the bottom, or for a drag within [SETTLE_SLACK] of it. Scrolls the screen makes itself, counted in
 * [TimelineScroll.screenScrolls], never turn following off.
 */
@Composable
private fun FollowWhileAtBottom(
    listState: LazyListState,
    scroll: TimelineScroll,
) {
    val yours = remember(listState) { YourScroll() }
    val slackPx = with(LocalDensity.current) { SETTLE_SLACK.roundToPx() }
    val tell: (YourScroll.Change?) -> Unit = { change ->
        when (change) {
            YourScroll.Change.STARTED -> {
                scroll.userStarted()
            }

            YourScroll.Change.DRAG_SETTLED, YourScroll.Change.SCROLL_SETTLED -> {
                val at =
                    settledAt(
                        byDrag = change == YourScroll.Change.DRAG_SETTLED,
                        aboveBottom = listState.canScrollForward,
                        nearBottom = listState.layoutInfo.settledAtBottom(slackPx),
                    )
                scroll.userSettled(at.atBottom, at.shortOfBottom)
            }

            null -> {
                Unit
            }
        }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions
            .filterIsInstance<DragInteraction.Start>()
            .collect { tell(yours.dragStarted()) }
    }
    LaunchedEffect(listState) {
        // Read together, so a scroll of the screen's own is never seen as running without its count.
        snapshotFlow { listState.isScrollInProgress to scroll.screenScrolls.active }
            .distinctUntilChanged()
            .collect { (inProgress, screens) -> tell(yours.progress(inProgress, screens)) }
    }
}

/**
 * Tells [scroll] each time the list lays out again while nothing scrolls it: the keyboard opening, a fold, a new
 * item, a message that grew, or a row above the last that laid out late. See [BottomWatch].
 */
@Composable
private fun StayAtBottom(
    listState: LazyListState,
    scroll: TimelineScroll,
) {
    LaunchedEffect(listState, scroll) {
        val watch = BottomWatch(scroll)
        snapshotFlow { ListShape.of(listState.layoutInfo) to listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { (shape, scrolling) -> watch.seen(shape, scrolling, atBottom = !listState.canScrollForward) }
    }
}

/**
 * Compares each [ListShape] the list settles in with the one before, and tells [scroll] through
 * [TimelineScroll.laidOut]. Shapes seen while a scroll runs are skipped, so the one a scroll ends in is compared with
 * the one before it started: a row that laid out late during the screen's own scroll to the end is still seen.
 */
internal class BottomWatch(
    private val scroll: TimelineScroll,
) {
    private var last: ListShape? = null

    fun seen(
        shape: ListShape,
        scrolling: Boolean,
        atBottom: Boolean,
    ) {
        if (scrolling) return
        val before = last
        last = shape
        if (before != null) scroll.laidOut(shape.movesTheBottom(before), atBottom)
    }
}

/**
 * Where the bottom of the list is: its height, its item count, and the height and end of its last item while that
 * item is on screen.
 *
 * @property lastItemEnd where the last item ends in the viewport, or null while it is off screen. A row above it that
 *   grows moves it.
 */
internal data class ListShape(
    val viewportHeight: Int,
    val itemCount: Int,
    val lastItemHeight: Int?,
    val lastItemEnd: Int? = null,
) {
    /**
     * True when the change from [before] can leave a following list above its bottom whenever it happens. A last item
     * that moved down or went off screen while nothing else changed was pushed by a row above it. That counts only
     * just after a scroll to the end (see [TimelineScroll.laidOut]): later, it is a card you opened.
     */
    fun movesTheBottom(before: ListShape): Boolean =
        viewportHeight != before.viewportHeight ||
            itemCount != before.itemCount ||
            (lastItemHeight != null && lastItemHeight != before.lastItemHeight)

    companion object {
        fun of(info: LazyListLayoutInfo): ListShape {
            val last = info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == info.totalItemsCount - 1 }
            return ListShape(
                info.viewportSize.height,
                info.totalItemsCount,
                last?.size,
                last?.let { it.offset + it.size },
            )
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

/** How far above the bottom your own scroll may stop and still count as at the bottom: about one line of text. */
private val SETTLE_SLACK = 24.dp

/**
 * Runs the scrolls to the end that this asks for, one [scrollToEnd] at a time. An ask made while one runs gets its own
 * scroll once that one returns, so no ask is lost. A scroll that your own scroll beats is dropped, and does not end
 * this: that would stop every later scroll to the end for as long as Chat is shown. Once a scroll reaches the end,
 * rows that lay out late are followed through [TimelineScroll.laidOut], with no frame loop.
 */
internal suspend fun TimelineScroll.followEndRequests(scrollToEnd: suspend () -> Unit) {
    snapshotFlow { endRequest }.collect {
        if (takeEndRequest() && unlessBeaten { screenScrolls.run { scrollToEnd() } }) scrolledToEnd()
    }
}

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
        scroll.bringIntoView(rows.indexOfFirst { it.shows(target) }, { listState.animateScrollToItem(it) }, onDone)
    }
}

/**
 * Moves the list to the row at [index] with [animate], unless it is -1, then tells [onDone]. Another scroll may beat
 * this one: the jump is then done all the same, or the screen would keep waiting for it and stop telling the scroll
 * rule about new content.
 */
internal suspend fun TimelineScroll.bringIntoView(
    index: Int,
    animate: suspend (index: Int) -> Unit,
    onDone: () -> Unit,
) {
    if (index >= 0) {
        jumpedAway()
        unlessBeaten { screenScrolls.run { animate(index) } }
    }
    onDone()
}
