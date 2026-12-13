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
 * Tells [onResized] whether the list is at its bottom each time its height, its item count or its last item's
 * height changes while you are not scrolling it: the keyboard opening, a fold, or a message that grew.
 */
@Composable
private fun StayAtBottom(
    listState: LazyListState,
    onResized: (Boolean) -> Unit,
) {
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            Triple(info.viewportSize.height, info.totalItemsCount, last?.let { it.index to it.size })
        }.distinctUntilChanged()
            .collect { if (!listState.isScrollInProgress) onResized(!listState.canScrollForward) }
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

internal suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    if (lastIndex < 0) return
    // An offset past the item's height clamps to the end, so a tall last message shows its bottom.
    scrollToItem(lastIndex, Int.MAX_VALUE)
}
