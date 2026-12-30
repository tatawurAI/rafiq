package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StepGroupsTest {
    private fun tool(
        key: String,
        status: ToolCallStatus = ToolCallStatus.COMPLETED,
        approval: ApprovalCard? = null,
    ) = TimelineItem.Tool(key, 0, ToolCallKind.COMMAND, "ls $key", null, status, approval)

    private fun message(key: String) = TimelineItem.Message(key, 0, MessageRole.AGENT, emptyList(), isStreaming = false)

    // Seen on the phone: a run of commands, one card each, pushed the conversation off the screen.
    @Test
    fun steps_that_follow_one_another_become_one_group_and_a_lone_step_stays_a_card() {
        val rows = groupSteps(listOf(message("m1"), tool("t1"), tool("t2"), tool("t3"), message("m2"), tool("t4")))

        assertEquals(
            listOf("m1", "steps:t1", "m2", "t4"),
            rows.map { it.key },
        )
        assertEquals(listOf("t1", "t2", "t3"), (rows[1] as TimelineRow.Steps).tools.map { it.key })
    }

    @Test
    fun a_step_waiting_for_your_approval_always_stands_alone_and_splits_the_run() {
        val asking = tool("t2", ToolCallStatus.PENDING, approval = approvalCard())

        val rows = groupSteps(listOf(tool("t1"), asking, tool("t3"), tool("t4")))

        assertEquals(listOf("t1", "t2", "steps:t3"), rows.map { it.key })
        assertTrue(rows[1] is TimelineRow.Single)
    }

    @Test
    fun a_group_keeps_its_key_as_steps_join_it() {
        val two = groupSteps(listOf(tool("t1"), tool("t2"))).single()
        val three = groupSteps(listOf(tool("t1"), tool("t2"), tool("t3"))).single()

        assertEquals(two.key, three.key)
    }

    @Test
    fun the_summary_names_the_latest_step_and_says_when_one_runs_or_failed() {
        val summary =
            stepsSummary(listOf(tool("t1", ToolCallStatus.FAILED), tool("t2"), tool("t3", ToolCallStatus.IN_PROGRESS)))

        assertEquals(StepsSummary(3, tool("t3", ToolCallStatus.IN_PROGRESS), running = true, failed = 1), summary)
    }

    // Each build of the chat made a new row for every item, so the screen drew every visible row again per token.
    @Test
    fun a_build_from_an_unchanged_timeline_gives_the_very_same_rows() {
        val items = listOf(message("m1"), tool("t1"), tool("t2"), message("m2"), tool("t3"))
        val first = groupSteps(items)

        val second = groupSteps(items.toList(), first)

        assertEquals(first.size, second.size)
        first.zip(second).forEach { (was, now) -> assertSame(was, now) }
    }

    @Test
    fun only_the_rows_whose_items_changed_are_made_again() {
        val m1 = message("m1")
        val t1 = tool("t1")
        val t2 = tool("t2")
        val first = groupSteps(listOf(m1, t1, t2, message("m2")))

        // The reply was replaced by a longer one, a step joined the group, and an older message came in front.
        val second = groupSteps(listOf(message("m0"), m1, t1, t2, tool("t4"), message("m2")), first)

        assertSame(first[0], second[1])
        assertNotSame(first[1], second[2], "a group that gained a step is a new row")
        assertEquals(listOf("t1", "t2", "t4"), (second[2] as TimelineRow.Steps).tools.map { it.key })
        assertNotSame(first[2], second[3])

        // Built again from the same items, as after an event of another thread: nothing is made again.
        groupSteps(second.items(), second).zip(second).forEach { (now, was) -> assertSame(was, now) }
    }

    private fun List<TimelineRow>.items(): List<TimelineItem> =
        flatMap { row ->
            when (row) {
                is TimelineRow.Single -> listOf(row.item)
                is TimelineRow.Steps -> row.tools
            }
        }

    private fun approvalCard(): ApprovalCard =
        ApprovalCard(
            id = "a1",
            sessionId = "s1",
            threadId = null,
            toolCallId = "t2",
            description = "Run it?",
            options = emptyList(),
            expiresAtMs = null,
        )

    // The chat list crashes on two rows with one key, and ids are opaque: a message and a step may share one.
    @Test
    fun a_message_and_a_step_with_one_id_get_different_list_keys() {
        val rows = groupSteps(listOf(message("same"), tool("same")))

        assertEquals(listOf("same", "same"), rows.map { it.key })
        assertEquals(2, rows.map { it.listKey }.toSet().size)
    }
}
