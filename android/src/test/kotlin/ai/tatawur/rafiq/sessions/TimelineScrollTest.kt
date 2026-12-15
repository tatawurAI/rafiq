package ai.tatawur.rafiq.sessions

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
}
