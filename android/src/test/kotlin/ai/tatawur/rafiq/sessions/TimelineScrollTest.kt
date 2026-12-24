package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.MutatorMutex
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The timeline runs its scroll to the end from an effect keyed on [TimelineScroll.endRequest]. Compose sees that key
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
            val scroll = TimelineScroll()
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
        val scroll = TimelineScroll()

        scroll.returned()
        assertTrue(scroll.takeEndRequest())
        scroll.userSettled(atBottom = false)
        scroll.returned()

        assertFalse(scroll.takeEndRequest())
    }

    // An ask during a settle must neither cancel it nor be lost. One it did not take starts the next settle after.
    @Test
    fun an_ask_during_a_settle_waits_for_it_and_then_gets_its_own() =
        runTest(UnconfinedTestDispatcher()) {
            val scroll = TimelineScroll()
            val settles = mutableListOf<String>()
            val firstDone = CompletableDeferred<Unit>()
            var started = 0
            backgroundScope.launch {
                scroll.followEndRequests {
                    val name = "settle ${++started}"
                    settles += "$name started"
                    if (name == "settle 1") firstDone.await()
                    settles += "$name ended"
                }
            }

            scroll.returned()
            Snapshot.sendApplyNotifications()
            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            firstDone.complete(Unit)
            Snapshot.sendApplyNotifications()

            assertEquals(listOf("settle 1 started", "settle 1 ended", "settle 2 started", "settle 2 ended"), settles)
        }

    // Seen on the phone: after you scrolled up while a reply streamed, "Jump to latest", sending and following new
    // messages all stopped scrolling to the end until you left Chat.
    @Test
    fun a_settle_that_gave_way_to_your_scroll_leaves_later_asks_served() =
        runTest(UnconfinedTestDispatcher()) {
            val list = MutatorMutex()
            val yourDrag = backgroundScope.launch { list.mutate(MutatePriority.UserInput) { awaitCancellation() } }
            var scrolls = 0
            val scroll = TimelineScroll()
            val target =
                object : EndTarget {
                    override val userScrolling = false
                    override val aboveBottom = false

                    override suspend fun scrollToEnd() {
                        list.mutate { scrolls++ }
                    }
                }
            var nowNs = 0L
            backgroundScope.launch {
                scroll.followEndRequests { newAsk ->
                    settleAtEnd(target, newAsk, frame = {
                        nowNs += FRAME_NS
                        nowNs
                    })
                }
            }

            scroll.contentChanged("msg-2")
            Snapshot.sendApplyNotifications()
            yourDrag.cancel()
            scroll.jumpedToLatest()
            Snapshot.sendApplyNotifications()

            assertEquals(1, scrolls, "the jump scrolled to the end")
        }

    // A "Jump to it" that another scroll cut off, such as a settle that took over, must still count as done. The screen
    // waits for it before it tells the scroll rule about new content again.
    @Test
    fun a_jump_to_a_row_that_another_scroll_cuts_off_is_still_done() =
        runTest(UnconfinedTestDispatcher()) {
            val list = MutatorMutex()
            val scroll = TimelineScroll()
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

    private companion object {
        const val FRAME_NS = 16_000_000L
    }
}
