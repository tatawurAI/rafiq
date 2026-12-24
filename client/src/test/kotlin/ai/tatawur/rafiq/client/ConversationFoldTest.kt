package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How the chat folds a thread's earlier conversations, and which tabs it hides with them. */
class ConversationFoldTest {
    private val session = Session("ses_1", "fake", "/work/weather-app", "weather-app", AgentState.DONE, 1, 1)
    private val opening =
        listOf(
            EventPayload.SessionUpdated(session),
            EventPayload.ThreadUpdated(thread("main", ThreadKind.MAIN)),
            EventPayload.ThreadUpdated(thread("pane-1", ThreadKind.WORKER, parent = "main")),
        )

    private fun events(payloads: List<EventPayload>) =
        payloads.mapIndexed { i, payload -> Event("ses_1", i + 1L, 0, payload) }

    // The chat finds a conversation start by binary search, so every fold here checks the order it relies on.
    private fun fold(payloads: List<EventPayload>) =
        SessionReducer.fold("ses_1", events(payloads)).also { state ->
            for ((thread, items) in state.timelines) {
                assertTrue(items.zipWithNext().all { (a, b) -> a.seq <= b.seq }, "$thread is not in seq order")
            }
        }

    private fun thread(
        id: String,
        kind: ThreadKind,
        parent: String? = null,
        status: AgentState = AgentState.DONE,
    ) = AgentThread(id, "ses_1", parent, kind, id, status)

    private fun say(
        id: String,
        threadId: String = "main",
    ) = EventPayload.Message(id, threadId, MessageRole.AGENT, listOf(ContentBlock.Markdown(id)))

    private fun started(threadId: String = "main") =
        EventPayload.ConversationStarted(threadId, ConversationStartReason.CLEAR)

    private fun keys(items: List<TimelineItem>) = items.map { it.key }

    @Test
    fun two_conversations_in_a_row_fold_into_one_row_that_opens_in_order() {
        val log = events(opening + say("a") + started() + say("b") + started() + say("c"))
        val state = SessionReducer.fold("ses_1", log)

        assertEquals(listOf("earlier:main", "c"), keys(state.chatTimeline("main", expanded = false)))
        val opened = state.chatTimeline("main", expanded = true, state.readEarlier(log))
        assertEquals(listOf("earlier:main", "a", "b", "c"), keys(opened))
        assertEquals(
            2,
            (state.chatTimeline("main", expanded = false).first() as TimelineItem.EarlierConversation).messages,
        )
    }

    @Test
    fun a_new_conversation_in_one_pane_does_not_fold_another() {
        val state =
            fold(opening + say("main-old") + say("pane-old", "pane-1") + started("pane-1") + say("pane-new", "pane-1"))

        assertEquals(listOf("main-old"), keys(state.chatTimeline("main", expanded = false)))
        assertEquals(listOf("earlier:pane-1", "pane-new"), keys(state.chatTimeline("pane-1", expanded = false)))
    }

    // Opening is view state. A conversation that starts after you opened the row folds it again.
    @Test
    fun an_opened_earlier_conversation_folds_again_when_a_newer_one_starts() {
        val once = fold(opening + say("a") + started() + say("b"))
        val opened = once.toggleEarlier("main", emptyMap())
        assertTrue(once.earlierExpanded("main", opened))
        assertEquals(emptyMap(), once.toggleEarlier("main", opened))

        val twice = fold(opening + say("a") + started() + say("b") + started())

        assertFalse(twice.earlierExpanded("main", opened))
        assertFalse(twice.earlierExpanded("pane-1", opened), "a thread with no conversation start has nothing open")
        assertEquals(opened, twice.toggleEarlier("pane-1", opened))
    }

    @Test
    fun cards_you_can_still_act_on_stay_out_of_the_fold() {
        val state =
            fold(
                opening +
                    EventPayload.SessionPortsChanged(
                        listOf(OpenPort(5173, "node - 5173"), OpenPort(8000, "python3 - 8000")),
                    ) +
                    EventPayload.PreviewAvailable("p-open", "https://example.test", "node - 5173", 5173) +
                    EventPayload.PreviewAvailable("p-gone", "https://example.test", "python3 - 8000", 8000) +
                    EventPayload.PreviewEnded("p-gone") +
                    EventPayload.SessionPortsChanged(listOf(OpenPort(5173, "node - 5173"))) +
                    say("a") +
                    started(),
            )

        val shown = keys(state.chatTimeline("main", expanded = false))

        assertEquals(listOf("earlier:main", "port:4:5173", "preview:p-open"), shown)
    }

    @Test
    fun a_subagent_of_an_ended_conversation_shows_again_when_it_works_again() {
        val sub = thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")
        val ended = fold(opening + EventPayload.ThreadUpdated(sub) + say("a") + started())
        assertEquals(setOf("sub-a1"), ended.hiddenThreads(emptyMap()))

        val back =
            fold(
                opening + EventPayload.ThreadUpdated(sub) + say("a") + started() +
                    EventPayload.ThreadUpdated(sub.copy(status = AgentState.WORKING)),
            )

        assertEquals(emptySet(), back.hiddenThreads(emptyMap()))
    }

    @Test
    fun a_new_conversation_lets_the_earlier_items_go_and_keeps_their_count() {
        val state = fold(opening + say("a") + say("b") + started() + say("c"))

        assertEquals(listOf("c"), keys(state.timelines.getValue("main")))
        assertEquals(EarlierFold(items = 2, messages = 2, firstSeq = 4, starts = listOf(6)), state.earlier["main"])
    }

    // The approval waited across the new conversation, so its card stayed. Once answered it folds, and the open row
    // shows it once, as it is now.
    @Test
    fun a_card_that_was_live_when_its_conversation_ended_folds_once_settled_and_shows_once_when_opened() {
        val asked =
            opening + say("a") +
                EventPayload.ToolCall(
                    "call_1",
                    "main",
                    ToolCallKind.COMMAND,
                    "rm -rf build",
                    status = ToolCallStatus.PENDING,
                ) +
                EventPayload.ApprovalRequest(
                    "appr_1",
                    "call_1",
                    "Run rm -rf build",
                    listOf(ApprovalOption("yes", ApprovalOptionKind.ALLOW_ONCE, "Yes")),
                ) +
                started() + say("b")
        val waiting = fold(asked)
        assertEquals(listOf("earlier:main", "call_1", "b"), keys(waiting.chatTimeline("main", expanded = false)))

        val log = events(asked + EventPayload.ApprovalResolved("appr_1", ApprovalOutcome.SELECTED, "yes"))
        val answered = SessionReducer.fold("ses_1", log)

        assertEquals(listOf("earlier:main", "b"), keys(answered.chatTimeline("main", expanded = false)))
        val opened = answered.chatTimeline("main", expanded = true, answered.readEarlier(log))
        assertEquals(listOf("earlier:main", "a", "call_1", "b"), keys(opened))
        assertEquals(null, (opened[2] as TimelineItem.Tool).approval)
    }

    @Test
    fun a_sign_in_that_ended_after_its_conversation_does_not_come_back_when_the_row_opens() {
        val log =
            events(
                opening + say("a") +
                    EventPayload.AuthRequired("auth_1", "github", AuthKind.DEVICE_CODE, "https://example.test/device") +
                    started() + EventPayload.AuthResolved("auth_1", AuthOutcome.COMPLETED) + say("b"),
            )
        val state = SessionReducer.fold("ses_1", log)

        assertEquals(listOf("earlier:main", "a", "b"), keys(state.chatTimeline("main", true, state.readEarlier(log))))
    }

    @Test
    fun a_subagent_of_an_earlier_conversation_shows_its_items_again_when_that_conversation_opens() {
        val sub = thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")
        val log = events(opening + EventPayload.ThreadUpdated(sub) + say("looked", "sub-a1") + started() + say("b"))
        val state = SessionReducer.fold("ses_1", log)

        assertEquals(emptyList(), state.timelines["sub-a1"].orEmpty())
        val history = state.readEarlier(log)
        assertEquals(listOf("looked"), keys(state.chatTimeline("sub-a1", expanded = false, history)))
    }

    // The bridge settles a turn before it marks a new conversation, so this is rare. When it happens, the step shows
    // in the conversation it was updated in, and once in the open row after a later conversation folds it again.
    @Test
    fun a_step_updated_after_its_conversation_ended_shows_once_in_the_conversation_it_was_updated_in() {
        val running =
            EventPayload.ToolCall(
                "call_1",
                "main",
                ToolCallKind.COMMAND,
                "make",
                status = ToolCallStatus.IN_PROGRESS,
            )
        val updated = opening + say("a") + running + started() + running.copy(status = ToolCallStatus.COMPLETED)
        assertEquals(listOf("earlier:main", "call_1"), keys(fold(updated).chatTimeline("main", expanded = false)))

        val log = events(updated + say("b") + started() + say("c"))
        val state = SessionReducer.fold("ses_1", log)

        val opened = state.chatTimeline("main", expanded = true, state.readEarlier(log))
        assertEquals(listOf("earlier:main", "a", "call_1", "b", "c"), keys(opened))
        assertEquals(ToolCallStatus.COMPLETED, (opened[2] as TimelineItem.Tool).status)
    }

    // A row the cache skipped, as one that no longer decodes, leaves a gap: the read stops there, as a fold does.
    @Test
    fun an_earlier_conversation_with_a_gap_in_the_cache_opens_up_to_the_gap() {
        val log = events(opening + say("a") + say("b") + say("c") + started() + say("d"))
        val state = SessionReducer.fold("ses_1", log)

        val history = state.readEarlier(log.filterNot { it.seq == 5L })

        assertEquals(listOf("earlier:main", "a", "d"), keys(state.chatTimeline("main", expanded = true, history)))
        assertEquals(2, history.notShown)
    }

    @Test
    fun a_new_conversation_is_no_activity_on_the_threads_it_folds() {
        val sub = thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")
        val payloads = opening + EventPayload.ThreadUpdated(sub) + say("looked", "sub-a1") + started()
        val log = payloads.mapIndexed { i, payload -> Event("ses_1", i + 1L, 1_000L * (i + 1), payload) }

        val before = SessionReducer.fold("ses_1", log.dropLast(1))
        val after = SessionReducer.fold("ses_1", log)

        assertEquals(before.threadActivityMs, after.threadActivityMs)
    }

    // Ids are opaque, so a message and a step may share one. The chat shows both.
    @Test
    fun a_message_and_a_step_that_share_an_id_both_show() {
        val step = EventPayload.ToolCall("same", "main", ToolCallKind.READ, "Read", status = ToolCallStatus.COMPLETED)
        val state = fold(opening + say("old") + started() + say("same") + step)

        val shown = state.chatTimeline("main", expanded = false)

        assertEquals(listOf("earlier:main", "same", "same"), keys(shown))
        assertEquals(
            setOf(TimelineItem.Message::class, TimelineItem.Tool::class),
            shown.drop(1).map { it::class }.toSet(),
        )
    }

    // The chat skips its de-duplication pass when the timeline knows no two items share a type and key. Two that do
    // still show once, since the chat list crashes on two rows with one key.
    @Test
    fun two_items_of_one_type_and_key_show_once() {
        fun message(
            key: String,
            seq: Long,
        ) = TimelineItem.Message(key, seq, MessageRole.AGENT, listOf(ContentBlock.Markdown(key)), isStreaming = false)
        val twice = listOf(message("a", 1), message("a", 2), message("b", 3))

        for (items in listOf(Timeline.of(twice), twice)) {
            val state = SessionScreenState("ses_1", timelines = mapOf("main" to items))

            assertEquals(listOf("a", "b"), keys(state.chatTimeline("main", expanded = false)))
        }
    }

    // A step that finishes after later items keeps its place and its seq, so the timeline stays in seq order.
    @Test
    fun a_step_that_finishes_after_a_later_message_keeps_its_place() {
        fun step(status: ToolCallStatus) =
            EventPayload.ToolCall("call_1", "main", ToolCallKind.READ, "Read", status = status)
        val state =
            fold(opening + step(ToolCallStatus.IN_PROGRESS) + say("a") + step(ToolCallStatus.COMPLETED) + say("b"))

        assertEquals(listOf("call_1", "a", "b"), keys(state.chatTimeline("main", expanded = false)))
    }
}
