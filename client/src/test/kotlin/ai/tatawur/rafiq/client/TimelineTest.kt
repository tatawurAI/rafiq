package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import kotlin.test.Test
import kotlin.test.assertEquals

/** The timeline's index stays right where the reducer does not go: two items with one type and key. */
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
}
