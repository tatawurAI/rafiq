package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.MutatorMutex
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The timeline runs its scrolls to the end from an effect keyed on [TimelineScroll.endRequest]. Compose sees that key
 * only as it is when the next frame reads it, so these tests watch it the same way: through [snapshotFlow], with
 * [Snapshot.sendApplyNotifications] standing in for the frame.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TimelineScrollTest {
    // Seen on the phone after a long time away: catch-up kept arriving as the first scroll to the end finished, and
    // the list stopped short of the bottom and never followed again, not even on "Jump to latest".
    @Test
    fun new_content_as_a_scroll_to_the_end_finishes_asks_for_another() =
        runTest(UnconfinedTestDispatcher()) {
            val scroll = TimelineScroll(clock = { nowNs })
            val asks = mutableListOf<Boolean>()
            backgroundScope.launch { snapshotFlow { scroll.endRequest }.collect { asks += scroll.takeEndRequest() } }

            scroll.returned()
            Snapshot.sendApplyNotifications()
            // The next batch of catch-up arrives just as the first scroll to the end finishes.
            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            scroll.jumpedToLatest()
            Snapshot.sendApplyNotifications()

            assertEquals(listOf(false, true, true, true), asks)
        }

    // Coming back from Terminal while you read higher up must not pull the list down for an ask already done.
    @Test
    fun an_ask_already_taken_is_not_taken_again() {
        val scroll = TimelineScroll(clock = { nowNs })

        scroll.returned()
        assertTrue(scroll.takeEndRequest())
        scroll.userSettled(atBottom = false)
        scroll.returned()

        assertFalse(scroll.takeEndRequest())
    }

    // An ask during a scroll to the end must neither cancel it nor be lost: it gets its own scroll after.
    @Test
    fun an_ask_during_a_scroll_waits_for_it_and_then_gets_its_own() =
        runTest(UnconfinedTestDispatcher()) {
            val scroll = TimelineScroll(clock = { nowNs })
            val scrolls = mutableListOf<String>()
            val firstDone = CompletableDeferred<Unit>()
            var started = 0
            backgroundScope.launch {
                scroll.followEndRequests {
                    val name = "scroll ${++started}"
                    scrolls += "$name started"
                    if (name == "scroll 1") firstDone.await()
                    scrolls += "$name ended"
                }
            }

            scroll.returned()
            Snapshot.sendApplyNotifications()
            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            firstDone.complete(Unit)
            Snapshot.sendApplyNotifications()

            assertEquals(listOf("scroll 1 started", "scroll 1 ended", "scroll 2 started", "scroll 2 ended"), scrolls)
        }

    // Seen on the phone: after you scrolled up while a reply streamed, "Jump to latest", sending and following new
    // messages all stopped scrolling to the end until you left Chat.
    @Test
    fun a_scroll_that_gave_way_to_your_scroll_leaves_later_asks_served() =
        runTest(UnconfinedTestDispatcher()) {
            val list = MutatorMutex()
            val yourDrag = backgroundScope.launch { list.mutate(MutatePriority.UserInput) { awaitCancellation() } }
            var scrolls = 0
            val scroll = TimelineScroll(clock = { nowNs })
            backgroundScope.launch { scroll.followEndRequests { list.mutate { scrolls++ } } }

            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            yourDrag.cancel()
            scroll.jumpedToLatest()
            Snapshot.sendApplyNotifications()

            assertEquals(1, scrolls, "the jump scrolled to the end")
        }

    // Seen on the phone: "Jump to latest" stopped short when an image above the last message loaded after the jump. A
    // message, table or code block that lays out over several frames does the same while a reply streams.
    @Test
    fun a_row_that_lays_out_late_after_a_scroll_to_the_end_is_followed() =
        runTest(UnconfinedTestDispatcher()) {
            val (scroll, scrolls) = followed()

            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            nowNs += HALF_SECOND_NS
            // Only the last row's end moved: a row above it grew.
            scroll.laidOut(movesTheBottom = false, atBottom = false)
            Snapshot.sendApplyNotifications()

            assertEquals(2, scrolls(), "scrolled again to the new bottom")
        }

    // A card you open higher up, well after the last scroll to the end, pushes the bottom down. The list stays put.
    @Test
    fun a_card_opened_after_the_rows_settled_does_not_move_the_list() =
        runTest(UnconfinedTestDispatcher()) {
            val (scroll, scrolls) = followed()

            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            nowNs += TimelineScroll.SETTLE_NS
            scroll.laidOut(movesTheBottom = false, atBottom = false)
            Snapshot.sendApplyNotifications()

            assertEquals(1, scrolls())
        }

    // Your own scroll ends the time in which late rows are followed, so it is not pulled back down after it settles.
    @Test
    fun your_scroll_ends_the_following_of_late_rows() =
        runTest(UnconfinedTestDispatcher()) {
            val (scroll, scrolls) = followed()

            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            // You drag and stop at the bottom, so the list follows again, then open a card above the last row.
            scroll.userStarted()
            scroll.userSettled(atBottom = true)
            scroll.laidOut(movesTheBottom = false, atBottom = false)
            Snapshot.sendApplyNotifications()

            assertEquals(1, scrolls())
        }

    // Chat leaving the screen cancels a scroll to the end mid-way. That must stay a cancellation, not count as your
    // scroll beating it: the caller would carry on and scroll a list that is gone. Through followEndRequests the two
    // look the same, since its flow stops at its next emit either way, so this pins unlessBeaten itself.
    @Test
    fun a_scroll_cancelled_mid_way_is_cancelled_not_beaten() =
        runTest(UnconfinedTestDispatcher()) {
            var carriedOn = false
            val scrolling =
                launch {
                    unlessBeaten { awaitCancellation() }
                    carriedOn = true
                }

            scrolling.cancel()
            scrolling.join()

            assertTrue(scrolling.isCancelled)
            assertFalse(carriedOn)
        }

    @Test
    fun a_scroll_to_the_end_cancelled_when_chat_leaves_opens_no_settle_time() =
        runTest(UnconfinedTestDispatcher()) {
            val scroll = TimelineScroll(clock = { nowNs })
            val follow = launch { scroll.followEndRequests { awaitCancellation() } }
            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            val asked = scroll.endRequest

            follow.cancel()
            follow.join()
            scroll.laidOut(movesTheBottom = false, atBottom = false)

            assertTrue(follow.isCancelled)
            assertEquals(asked, scroll.endRequest, "a late row is not followed after a scroll that never ended")
        }

    // A "Jump to it" that another scroll cut off, such as a settle that took over, must still count as done. The screen
    // waits for it before it tells the scroll rule about new content again.
    @Test
    fun a_jump_to_a_row_that_another_scroll_cuts_off_is_still_done() =
        runTest(UnconfinedTestDispatcher()) {
            val list = MutatorMutex()
            val scroll = TimelineScroll(clock = { nowNs })
            var done = false
            val jump =
                launch {
                    scroll.bringIntoView(index = 3, animate = { list.mutate { awaitCancellation() } }, onDone = {
                        done =
                            true
                    })
                }

            list.mutate {}
            jump.join()

            assertTrue(done)
        }

    private var nowNs = 0L

    /** A scroll whose clock is [nowNs], with its asks for the end served, and how many scrolls ran. */
    private fun TestScope.followed(): Pair<TimelineScroll, () -> Int> {
        val scroll = TimelineScroll(clock = { nowNs })
        var scrolls = 0
        backgroundScope.launch { scroll.followEndRequests { scrolls++ } }
        return scroll to { scrolls }
    }

    private companion object {
        const val HALF_SECOND_NS = 500_000_000L
    }
}
