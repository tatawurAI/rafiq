package ai.tatawur.rafiq.client

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Folding a long conversation costs about the same per event however long the chat already is. A fold that copied
 * the timeline for each event allocated 8.5 GB for these 100,000 events, which on a phone keeps the garbage collector
 * running flat out (issue #152).
 */
class FoldCostTest {
    @Test
    fun folding_one_long_conversation_does_not_copy_its_timeline_for_each_event() {
        val events = LongSession.events(100_000, conversations = 1)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.currentThreadAllocatedBytes

        val state = SessionReducer.fold(LongSession.SESSION_ID, events)

        val allocated = threads.currentThreadAllocatedBytes - before
        assertEquals(events.last().seq, state.lastSeq)
        assertTrue(allocated < MOST_BYTES, "the fold allocated $allocated bytes")
    }

    private companion object {
        // The fold allocates about 650 MB here. Copying the timeline per event costs over ten times that.
        const val MOST_BYTES = 2_000_000_000L
    }
}
