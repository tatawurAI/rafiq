package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The timeline's index stays right where the reducer does not go, and two versions of a long chat compare cheaply. */
class TimelineTest {
    private fun message(
        key: String,
        seq: Long,
        text: String = key,
    ) = TimelineItem.Message(key, seq, MessageRole.AGENT, listOf(ContentBlock.Markdown(text)), isStreaming = false)

    @Test
    fun two_items_with_one_key_keep_finding_the_first_when_either_changes() {
        val twice = Timeline.of(listOf(message("a", 1), message("b", 2), message("a", 3)))
        assertEquals(0, twice.indexOfKey<TimelineItem.Message>("a"))

        val secondChanged = twice.set(2, message("c", 3))
        assertEquals(0, secondChanged.indexOfKey<TimelineItem.Message>("a"))
        assertEquals(2, secondChanged.indexOfKey<TimelineItem.Message>("c"))

        val firstChanged = twice.set(0, message("a", 1, "edited"))
        assertEquals(0, firstChanged.indexOfKey<TimelineItem.Message>("a"))
        assertEquals(0, twice.add(message("a", 4)).indexOfKey<TimelineItem.Message>("a"))
    }

    @Test
    fun a_timeline_knows_when_two_items_share_a_type_and_key() {
        val distinct = Timeline.of(listOf(message("a", 1), message("b", 2)))
        assertTrue(distinct.distinctSlots)
        assertFalse(distinct.add(message("a", 3)).distinctSlots)
        assertFalse(Timeline.of(listOf(message("a", 1), message("a", 2))).distinctSlots)
        assertFalse(distinct.set(1, message("a", 2)).distinctSlots, "a change can make two share one")
    }

    // The state flows skip a state equal to the last one, so each event compares the new chat with the old.
    @Test
    fun two_versions_of_a_long_timeline_are_told_apart_by_their_last_items() {
        val compared = intArrayOf(0)

        fun chat(last: String) =
            Timeline.of(
                (1..LONG).map { counted("m:$it", it.toLong(), compared) } + counted(last, LONG + 1L, compared),
            )
        val before = chat("streaming")

        assertNotEquals(before, chat("streamed"))
        assertTrue(compared[0] <= 1, "compared ${compared[0]} items to tell two versions apart")

        assertEquals(before, chat("streaming"))
        assertEquals(before.hashCode(), chat("streaming").hashCode())
        assertEquals<List<TimelineItem>>(before.toList(), before)
        assertEquals<List<TimelineItem>>(before, before.toList())
    }

    // A message whose blocks count how often they are compared, so the test counts the work and not the time.
    private fun counted(
        key: String,
        seq: Long,
        compared: IntArray,
    ) = TimelineItem.Message(
        key,
        seq,
        MessageRole.AGENT,
        CountedBlocks(listOf(ContentBlock.Markdown("x")), compared),
        false,
    )

    private class CountedBlocks(
        private val blocks: List<ContentBlock>,
        private val compared: IntArray,
    ) : AbstractList<ContentBlock>() {
        override val size: Int get() = blocks.size

        override fun get(index: Int): ContentBlock = blocks[index]

        override fun equals(other: Any?): Boolean {
            compared[0]++
            return super.equals(other)
        }

        override fun hashCode(): Int = super.hashCode()
    }

    private companion object {
        const val LONG = 10_000
    }
}
