package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Counts the scrolls the screen makes itself, such as a scroll to the end or "Jump to it", while they run. Any other
 * scroll of the list is yours, whatever moved it: a drag, a mouse wheel, a keyboard or TalkBack. It is snapshot
 * state, so a reader sees it change in the same snapshot as the list's own scroll state.
 */
@Stable
internal class ScreenScrolls {
    private var running by mutableIntStateOf(0)

    /** True while one of the screen's own scrolls runs. */
    val active: Boolean get() = running > 0

    /** Runs [scroll], which moves the list, as one of the screen's own scrolls. */
    suspend fun <T> run(scroll: suspend () -> T): T {
        running++
        try {
            return scroll()
        } finally {
            running--
        }
    }
}

/**
 * Tells your own scrolls apart from the screen's, so the chat rule hears when one starts and when it settles. A
 * drag says so at once. Any other scroll counts as yours when the list scrolls while none of the screen's own
 * scrolls runs. Yours settles when the list stops scrolling, after its fling, and says whether a drag was part of it.
 */
internal class YourScroll {
    private var yours = false
    private var byDrag = false

    /** What the rule hears. */
    enum class Change { STARTED, DRAG_SETTLED, SCROLL_SETTLED }

    /** You started a drag. */
    fun dragStarted(): Change? {
        byDrag = true
        return start()
    }

    /** The list started or stopped scrolling. [screens] is true while one of the screen's own scrolls runs. */
    fun progress(
        inProgress: Boolean,
        screens: Boolean,
    ): Change? =
        when {
            inProgress && !screens -> {
                start()
            }

            !inProgress && yours -> {
                yours = false
                (if (byDrag) Change.DRAG_SETTLED else Change.SCROLL_SETTLED).also { byDrag = false }
            }

            else -> {
                null
            }
        }

    private fun start(): Change? = if (yours) null else Change.STARTED.also { yours = true }
}

/**
 * Runs [scroll], which moves the list, and returns false if another scroll beat it. The list's scrolls take turns by
 * priority: one the screen starts while your drag or fling holds the list throws [CancellationException] at once, and
 * one that runs when another of the screen's own starts, such as a settle that takes over from "Jump to it", throws
 * it when it is cut off. The coroutine itself is still active then, which tells it apart from a real cancellation,
 * and that one is rethrown.
 */
@Suppress("SwallowedException") // The exception is the answer: another scroll won, and that is not an error.
internal suspend fun unlessBeaten(scroll: suspend () -> Unit): Boolean =
    try {
        scroll()
        true
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        false
    }

/** Where your settled scroll left the list, as the chat rule takes it. */
internal data class Settled(
    val atBottom: Boolean,
    val shortOfBottom: Boolean,
)

/**
 * Where your settled scroll left the list. A drag that stopped [nearBottom] counts as at the bottom, and if it is
 * still [aboveBottom] it is taken the rest of the way: a reply that streams grows under a finger that has stopped.
 * Any other scroll, a mouse wheel, a trackpad, a keyboard or TalkBack, counts only exactly at the bottom. It moves in
 * small steps, and one that stopped a line above the bottom on purpose must not be pulled back down.
 */
internal fun settledAt(
    byDrag: Boolean,
    aboveBottom: Boolean,
    nearBottom: Boolean,
): Settled =
    if (byDrag) {
        Settled(atBottom = nearBottom, shortOfBottom = nearBottom && aboveBottom)
    } else {
        Settled(atBottom = !aboveBottom, shortOfBottom = false)
    }

/**
 * True when your own scroll stopped at the bottom of the list, or within [slackPx] of it. While a reply streams, it
 * grows under a finger that has stopped moving, so a drag you ended at the bottom is often a few pixels short by the
 * time it settles. Only settling uses this. Whether the list sits above its bottom, for the jump button, stays exact.
 */
internal fun LazyListLayoutInfo.settledAtBottom(slackPx: Int): Boolean {
    val last = visibleItemsInfo.lastOrNull()?.takeIf { it.index == totalItemsCount - 1 }
    return when {
        totalItemsCount == 0 -> true
        last == null -> false
        else -> last.offset + last.size + afterContentPadding - viewportEndOffset <= slackPx
    }
}
