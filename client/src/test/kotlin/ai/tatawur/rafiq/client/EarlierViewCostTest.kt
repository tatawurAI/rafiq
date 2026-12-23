package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * With an earlier conversation open, the chat is drawn again for each streamed event. Its window can hold tens of
 * thousands of items, so the merge of the window with the state is built once per window: an event costs what the
 * current conversation holds (issue #168).
 */
class EarlierViewCostTest {
    @Test
    fun a_streamed_event_with_a_large_window_open_does_not_copy_or_sort_the_window_again() {
        val window =
            EarlierHistory(
                "main",
                start = WINDOW + 1L,
                timelines = mapOf("main" to (1..WINDOW).map { message("old:$it", it.toLong()) }),
                notShown = 0,
                fromSeq = 1,
            )
        val state =
            SessionScreenState(
                "ses_1",
                timelines = mapOf("main" to listOf(message("now:0", WINDOW + 2L))),
                conversationStarts = mapOf("main" to WINDOW + 1L),
                earlier = mapOf("main" to EarlierFold(WINDOW, WINDOW, 1, listOf(WINDOW + 1L))),
            )
        state.chatTimeline("main", expanded = true, window)
        val next =
            state.copy(
                timelines =
                    mapOf("main" to state.timelines.getValue("main") + message("now:1", WINDOW + 3L)),
            )
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

        val before = threads.currentThreadAllocatedBytes
        val chat = next.chatTimeline("main", expanded = true, window)
        val allocated = threads.currentThreadAllocatedBytes - before

        assertEquals(WINDOW + 3, chat.size)
        assertEquals("now:1", chat.last().key)
        assertTrue(allocated < MOST_BYTES, "drawing the chat again allocated $allocated bytes")
    }

    private fun message(
        key: String,
        seq: Long,
    ) = TimelineItem.Message(key, seq, MessageRole.AGENT, listOf(ContentBlock.Markdown(key)), isStreaming = false)

    private companion object {
        const val WINDOW = 50_000

        // A copy of the window's list alone is 200 KB, and a sort or a key set of it several MB.
        const val MOST_BYTES = 100_000L
    }
}
