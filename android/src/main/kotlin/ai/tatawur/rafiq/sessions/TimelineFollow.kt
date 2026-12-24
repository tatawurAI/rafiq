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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
    StayAtBottom(listState, scroll::resized)
    return offBottom(listState)
}

/**
 * Decides whether the list follows new content. Only your own scrolling changes it, by drag, mouse wheel, keyboard or
 * TalkBack: [TimelineScroll.userStarted] when it starts, and when it and its fling settle, the list follows again if
 * they ended at the bottom. Scrolls the screen makes itself, counted in [TimelineScroll.screenScrolls], never turn
 * following off.
 */
@Composable
private fun FollowWhileAtBottom(
    listState: LazyListState,
    scroll: TimelineScroll,
) {
    val yours = remember(listState) { YourScroll() }
    val tell: (YourScroll.Change?) -> Unit = { change ->
        when (change) {
            YourScroll.Change.STARTED -> scroll.userStarted()
            YourScroll.Change.SETTLED -> scroll.userSettled(atBottom = !listState.canScrollForward)
            null -> Unit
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
 * Runs the scrolls to the end that this asks for, one [settle] at a time. An ask made while a settle runs does
 * not restart it: the settle takes it and keeps watching for longer. An ask it did not take, because your own scroll
 * ended it first, starts the next settle once it returns, so no ask is lost. A [settle] must not throw when your own
 * scroll beats it: that would end this for as long as Chat is shown, and with it every later scroll to the end.
 */
internal suspend fun TimelineScroll.followEndRequests(settle: suspend (newAsk: () -> Boolean) -> Unit) {
    snapshotFlow { endRequest }.collect {
        if (takeEndRequest()) settle(::takeEndRequest)
    }
}

/** What [settleAtEnd] watches and moves: the timeline's list in the app, a fake in tests. */
internal interface EndTarget {
    /** True while your own drag or fling moves the list. */
    val userScrolling: Boolean

    /** True while the list can still scroll toward its end. */
    val aboveBottom: Boolean

    suspend fun scrollToEnd()
}

/** The timeline's list as an [EndTarget]. Its scrolls count as the screen's own in [screens]. */
internal class ListEnd(
    private val list: LazyListState,
    private val screens: ScreenScrolls,
    private val lastIndex: () -> Int,
) : EndTarget {
    override val userScrolling: Boolean get() = list.isScrollInProgress
    override val aboveBottom: Boolean get() = list.canScrollForward

    override suspend fun scrollToEnd() = screens.run { list.scrollToEnd(lastIndex()) }
}

/**
 * Scrolls to the end, then keeps the list there while rows settle: an image that loads, a message that lays out late
 * or catch-up that is still arriving can push the bottom down. It watches until [END_SETTLE_NS] pass with no new ask
 * taken through [newAsk], and your own scroll ends it at once, also when it beats one of the settle's scrolls.
 *
 * @param frame waits for the next frame and returns its time in nanoseconds.
 */
internal suspend fun settleAtEnd(
    target: EndTarget,
    newAsk: () -> Boolean,
    frame: suspend () -> Long = { withFrameNanos { it } },
) {
    var watching = target.tryScrollToEnd()
    var deadline = if (watching) frame() + END_SETTLE_NS else 0L
    while (watching) {
        val now = frame()
        val step = EndSettle.next(userScrolling = target.userScrolling, aboveBottom = target.aboveBottom)
        if (step == EndSettle.DONE) break
        // Taken before the deadline check, so an ask is either part of this settle or left for the next one.
        if (newAsk()) deadline = now + END_SETTLE_NS
        watching = now < deadline && (step != EndSettle.SCROLL || target.tryScrollToEnd())
    }
}

/** Scrolls to the end, or returns false when your own scroll holds the list and the scroll gave way to it. */
private suspend fun EndTarget.tryScrollToEnd(): Boolean = unlessBeaten { scrollToEnd() }

/**
 * Runs [scroll], which moves the list, and returns false if another scroll beat it. The list's scrolls take turns by
 * priority: one the screen starts while your drag or fling holds the list throws [CancellationException] at once, and
 * one that runs when another of the screen's own starts, such as a settle that takes over from "Jump to it", throws
 * it when it is cut off. The coroutine itself is still active then, which tells it apart from a real cancellation,
 * and that one is rethrown.
 */
@Suppress("SwallowedException") // The exception is the answer: your scroll won, and that is not an error.
internal suspend fun unlessBeaten(scroll: suspend () -> Unit): Boolean =
    try {
        scroll()
        true
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        false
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

/** How long a settle watches after it starts or takes an ask, in nanoseconds. */
internal const val END_SETTLE_NS = 1_500_000_000L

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
