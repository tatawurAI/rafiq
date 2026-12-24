package ai.tatawur.rafiq.client

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The chat is built again for each streamed event, so building it must not copy or walk the whole conversation into
 * a set. A de-duplication pass and a split of every item cost megabytes per event at this length (issue #169).
 */
class ChatTimelineCostTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun building_the_chat_of_a_long_conversation_does_not_copy_it() {
        // One conversation, and a second one after a new conversation began, with a port and an approval still live
        // from the first.
        for (conversations in listOf(1, 2)) {
            val state = SessionReducer.fold(LongSession.SESSION_ID, LongSession.events(EVENTS, conversations))
            state.chatTimeline("main", expanded = false)

            val before = threads.currentThreadAllocatedBytes
            val chat = state.chatTimeline("main", expanded = false)
            val allocated = threads.currentThreadAllocatedBytes - before

            assertEquals(
                state.timelines
                    .getValue("main")
                    .last()
                    .key,
                chat.last().key,
            )
            assertEquals(conversations == 2, chat.first() is TimelineItem.EarlierConversation)
            assertTrue(allocated < MOST_BYTES, "building a chat of ${chat.size} items allocated $allocated bytes")
        }
    }

    private companion object {
        const val EVENTS = 60_000

        // The chats hold about 19,000 and 9,500 items, and building one allocates about 2 KB. A copy of the shorter
        // one's list alone is about 40 KB, and a set of its keys over 1 MB.
        const val MOST_BYTES = 16_000L
    }
}
