package ai.tatawur.rafiq.sessions

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * Where one thread's timeline is scrolled to, and the [ChatFollow] rule that decides when it jumps
 * to the bottom. The session screen holds it above the fold split and above the Chat and Terminal
 * toggle, so folding to Flex Mode or coming back from Terminal keeps your reading position.
 *
 * The list state is made on first use, with the thread's items already loaded, so a thread opens at
 * its latest item without first drawing its oldest.
 */
@Stable
@Suppress("TooManyFunctions") // One entry for each thing the chat scroll rule hears about, kept together.
internal class TimelineScroll(
    rule: ChatFollow = ChatFollow(),
    restored: LazyListState? = null,
    private val clock: () -> Long,
) {
    private var list: LazyListState? = restored

    var rule by mutableStateOf(rule)
        private set

    /** The scrolls of this thread's list that the screen makes itself, so the rest count as yours. */
    val screenScrolls = ScreenScrolls()

    /**
     * Counts the scrolls to the end asked for, and is 0 until the first. The timeline watches it, so each new ask
     * starts a settle or extends the one running. A flag would lose an ask made in the same frame that the last
     * scroll finished in: the frame would read it as still set, and nothing would scroll again.
     */
    var endRequest by mutableIntStateOf(0)
        private set

    // The last ask the timeline took, so Chat shown again does not redo an ask it already scrolled for.
    private var endRequestTaken = 0

    // Until when, by [clock], a move of the list's bottom counts as rows still laying out after a scroll to the end.
    // Null once you scroll yourself or the screen takes you away from the bottom.
    private var settlingUntil: Long? = null

    fun listState(lastIndex: Int): LazyListState =
        list ?: LazyListState(firstVisibleItemIndex = lastIndex.coerceAtLeast(0)).also { list = it }

    fun sent() = apply(rule.sent())

    fun contentChanged(lastKey: String?) = apply(rule.contentChanged(lastKey))

    fun returned() = apply(rule.returned())

    fun userStarted() {
        settlingUntil = null
        apply(rule.userStarted())
    }

    fun userSettled(
        atBottom: Boolean,
        shortOfBottom: Boolean = false,
    ) {
        if (!atBottom) settlingUntil = null
        apply(rule.userSettled(atBottom, shortOfBottom))
    }

    fun jumpedToLatest() = apply(rule.jumpedToLatest())

    fun jumpedAway() {
        settlingUntil = null
        apply(rule.jumpedAway())
    }

    fun resized(atBottom: Boolean) = apply(rule.resized(atBottom))

    /**
     * The list laid out again while nothing scrolled it. [movesTheBottom] says whether the change always moves the
     * bottom, as [ListShape.movesTheBottom] decides. Any other change counts too for [SETTLE_NS] after a scroll to the
     * end: a row above the last that lays out late, or an image that loads, pushes the bottom down then. Later, such a
     * change is a card you opened, and the list stays where it is.
     */
    fun laidOut(
        movesTheBottom: Boolean,
        atBottom: Boolean,
    ) {
        val settling = settlingUntil?.let { clock() < it } ?: false
        if (movesTheBottom || settling) resized(atBottom)
    }

    /**
     * The timeline scrolled to the end. Rows that lay out late are followed for [SETTLE_NS] from now, by [clock]. In
     * the app that clock is [mainThreadIdleNanos], so a main thread busy laying out those rows, on a cold open or back
     * from Terminal, does not use the time up, while a phone left idle at the bottom does.
     */
    fun scrolledToEnd() {
        settlingUntil = clock() + SETTLE_NS
    }

    /** True once for each ask in [endRequest] since the last call. The timeline then scrolls to the end. */
    fun takeEndRequest(): Boolean = (endRequest > endRequestTaken).also { endRequestTaken = endRequest }

    private fun apply(step: ChatFollow.Step) {
        rule = step.next
        if (step.scrollToEnd) endRequest++
    }

    companion object {
        /** How long after a scroll to the end a move of the bottom is taken as rows still laying out, in ns. */
        const val SETTLE_NS = 1_500_000_000L

        private const val FOLLOWING = "following"
        private const val NEW_BELOW = "new_below"
        private const val LAST_KEY = "last_key"
        private const val INDEX = "index"
        private const val OFFSET = "offset"

        val Saver: Saver<TimelineScroll, Any> =
            mapSaver(
                save = {
                    mapOf(
                        FOLLOWING to it.rule.following,
                        NEW_BELOW to it.rule.newBelow,
                        LAST_KEY to it.rule.lastSeenKey,
                        INDEX to it.list?.firstVisibleItemIndex,
                        OFFSET to it.list?.firstVisibleItemScrollOffset,
                    )
                },
                restore = { saved ->
                    val index = saved[INDEX] as Int?
                    val offset = saved[OFFSET] as Int?
                    TimelineScroll(
                        rule =
                            ChatFollow(
                                following = saved[FOLLOWING] as Boolean,
                                newBelow = saved[NEW_BELOW] as Boolean,
                                lastSeenKey = saved[LAST_KEY] as String?,
                            ),
                        restored = if (index != null && offset != null) LazyListState(index, offset) else null,
                        clock = ::mainThreadIdleNanos,
                    )
                },
            )
    }
}

/** A [TimelineScroll] per selected thread, so each tab opens at its latest item. */
@Composable
internal fun rememberTimelineScroll(threadId: String?): TimelineScroll =
    rememberSaveable(threadId, saver = TimelineScroll.Saver) { TimelineScroll(clock = ::mainThreadIdleNanos) }

/**
 * The time the calling thread has spent not running, in nanoseconds: elapsed time less the thread's own CPU time. Read
 * on the main thread, it grows while the screen waits for the next event and stands still while it composes and lays
 * out, so a long frame does not count against the time given to rows that lay out late.
 */
internal fun mainThreadIdleNanos(): Long = System.nanoTime() - SystemClock.currentThreadTimeMillis() * NANOS_PER_MS

private const val NANOS_PER_MS = 1_000_000L
