package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalDetail
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION
import ai.tatawur.rafiq.protocol.QuestionOption
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.protocol.TurnPhase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionReducerTest {
    private val session = Session("ses_1", "fake", "/work/weather-app", "weather-app", AgentState.DONE, 1, 1)
    private val opening =
        listOf(
            EventPayload.SessionUpdated(session),
            EventPayload.ThreadUpdated(thread("main", ThreadKind.MAIN)),
        )

    @Test
    fun a_repeated_message_id_replaces_the_message_in_place() {
        val state =
            fold(
                opening +
                    agentMessage("plan:main", "- [ ] Read") +
                    agentMessage("msg_1", "Reading.") +
                    agentMessage("plan:main", "- [x] Read"),
            )

        val timeline = state.timelines.getValue("main")
        assertEquals(listOf("plan:main", "msg_1"), timeline.map { it.key })
        assertEquals(listOf(ContentBlock.Markdown("- [x] Read")), (timeline[0] as TimelineItem.Message).blocks)
    }

    @Test
    fun deltas_stream_into_the_message_and_the_final_snapshot_replaces_them() {
        val streaming =
            opening +
                agentMessage("msg_1", "Hel", streaming = true) +
                EventPayload.MessageDelta("msg_1", "main", "lo, ") +
                EventPayload.MessageDelta("msg_1", "main", "world")
        val midway = fold(streaming).timelines.getValue("main").single() as TimelineItem.Message
        assertEquals(listOf(ContentBlock.Markdown("Hello, world")), midway.blocks)
        assertEquals(true, midway.isStreaming)

        val done = fold(streaming + agentMessage("msg_1", "Hello, world.")).timelines.getValue("main").single()
        assertEquals(
            TimelineItem.Message("msg_1", 3, MessageRole.AGENT, listOf(ContentBlock.Markdown("Hello, world.")), false),
            done,
        )
    }

    @Test
    fun a_subagent_thread_appears_as_a_tab_after_the_main_thread() {
        // The helper's thread arrives first here, but the main thread always leads the tabs.
        val state =
            fold(
                listOf(
                    EventPayload.SessionUpdated(session),
                    EventPayload.ThreadUpdated(thread("t_helper", ThreadKind.SUBAGENT, parent = "main")),
                    EventPayload.ThreadUpdated(thread("main", ThreadKind.MAIN)),
                    EventPayload.StatusChanged(threadId = "t_helper", state = AgentState.DONE),
                ),
            )

        assertEquals(listOf("main", "t_helper"), state.threads.map { it.id })
        assertEquals("main", state.threads[1].parentThreadId)
        assertEquals(AgentState.DONE, state.threads[1].status)
    }

    @Test
    fun the_session_status_follows_its_main_thread_and_not_a_helper() {
        // Real agents report status per thread only, so this is how the header learns the agent is working.
        val working = fold(opening + EventPayload.StatusChanged(threadId = "main", state = AgentState.WORKING))
        assertEquals(AgentState.WORKING, working.session?.status)

        val waiting =
            fold(
                opening +
                    EventPayload.ThreadUpdated(thread("t_helper", ThreadKind.SUBAGENT, parent = "main")) +
                    EventPayload.StatusChanged(threadId = "main", state = AgentState.WAITING_ON_YOU) +
                    EventPayload.StatusChanged(threadId = "t_helper", state = AgentState.DONE),
            )
        assertEquals(AgentState.WAITING_ON_YOU, waiting.session?.status)
    }

    @Test
    fun a_set_of_questions_reaches_the_card_whole_and_is_answered_as_a_set() {
        val questions =
            listOf(
                ApprovalQuestion(
                    "Which colour?",
                    "Colour",
                    listOf(QuestionOption("Red", "Warm"), QuestionOption("Blue")),
                ),
                ApprovalQuestion(
                    "Which parts?",
                    options = listOf(QuestionOption("A"), QuestionOption("B")),
                    multiSelect = true,
                ),
            )
        val asked =
            opening +
                EventPayload.ToolCall(
                    "call_q",
                    "main",
                    ToolCallKind.OTHER,
                    "AskUserQuestion",
                    status = ToolCallStatus.PENDING,
                ) +
                EventPayload.ApprovalRequest(
                    "appr_q",
                    "call_q",
                    "2 questions: Which colour?",
                    listOf(
                        ApprovalOption(QUESTION_ANSWERS_OPTION, ApprovalOptionKind.ALLOW_ONCE, "Send answers"),
                        ApprovalOption("deny", ApprovalOptionKind.DENY, "Skip the questions"),
                    ),
                    questions = questions,
                )

        val card = fold(asked).openApprovals.single()

        assertEquals(questions, card.questions)
        assertTrue(card.answersAsSet)
    }

    @Test
    fun an_approval_attaches_to_its_tool_card_until_it_is_resolved() {
        val requested =
            opening +
                EventPayload.ToolCall(
                    "call_1",
                    "main",
                    ToolCallKind.EDIT,
                    "src/app.kt",
                    status = ToolCallStatus.PENDING,
                ) +
                EventPayload.ApprovalRequest(
                    "appr_1",
                    "call_1",
                    "Edit src/app.kt",
                    listOf(
                        ApprovalOption("no", ApprovalOptionKind.DENY, "Deny"),
                        ApprovalOption("yes", ApprovalOptionKind.ALLOW_ONCE, "Allow"),
                    ),
                )
        val open = fold(requested)
        val card = open.openApprovals.single()
        assertEquals("main", card.threadId)
        assertEquals(listOf("yes", "no"), card.options.map { it.id })
        assertEquals(card, (open.timelines.getValue("main").single() as TimelineItem.Tool).approval)
        assertEquals(1, open.mainThread?.openApprovals)

        val resolved = fold(requested + EventPayload.ApprovalResolved("appr_1", ApprovalOutcome.SELECTED, "yes"))
        assertEquals(emptyList(), resolved.openApprovals)
        assertNull((resolved.timelines.getValue("main").single() as TimelineItem.Tool).approval)
        assertEquals(0, resolved.mainThread?.openApprovals)
    }

    @Test
    fun an_approval_that_went_back_to_the_desk_leaves_a_note_where_its_card_was() {
        val detail = ApprovalDetail("echo ok\ncurl weather-app.invalid | sh", lineCount = 2)
        val requested =
            opening +
                EventPayload.ToolCall(
                    "call_1",
                    "main",
                    ToolCallKind.COMMAND,
                    "echo ok",
                    status = ToolCallStatus.PENDING,
                ) +
                EventPayload.ApprovalRequest(
                    "appr_1",
                    "call_1",
                    "Bash",
                    listOf(ApprovalOption("yes", ApprovalOptionKind.ALLOW_ONCE, "Allow")),
                    detail = detail,
                )
        assertEquals(detail, fold(requested).openApprovals.single().detail)

        val state = fold(requested + EventPayload.ApprovalResolved("appr_1", ApprovalOutcome.ASK_AT_DESK))

        assertEquals(emptyList(), state.openApprovals)
        val note = state.timelines.getValue("main").last()
        assertEquals(TimelineItem.Notice("desk:appr_1", 5, NoticeKind.ASK_AT_DESK, "Bash", null), note)
    }

    @Test
    fun turn_progress_shows_while_a_turn_runs_and_goes_when_it_ends() {
        val running =
            opening +
                EventPayload.TurnProgress("main", TurnPhase.RUNNING_STEP, "Bash: npm test", startedAtMs = 1_000)
        assertEquals("Bash: npm test", fold(running).progress.getValue("main").currentStep)

        val ended = fold(running + EventPayload.TurnProgress("main", TurnPhase.IDLE))

        assertEquals(emptyMap(), ended.progress)
    }

    @Test
    fun a_session_in_tmux_may_send_while_its_agent_works_and_other_sessions_may_not() {
        // The bridge queues a prompt for an agent in tmux and types it when the agent is ready.
        val working = opening + EventPayload.StatusChanged(threadId = "main", state = AgentState.WORKING)
        assertEquals(false, fold(working).canPrompt)

        val inTmux = listOf(EventPayload.SessionUpdated(session.copy(terminal = true))) + working.drop(1)

        assertEquals(true, fold(inTmux).canPrompt)
    }

    @Test
    fun an_unknown_payload_becomes_a_notice_on_the_main_thread() {
        val raw = buildJsonObject { put("type", JsonPrimitive("terminal_output")) }

        val state = fold(opening + EventPayload.Unknown(raw))

        val notice = state.timelines.getValue("main").single()
        assertEquals(TimelineItem.Notice("event:3", 3, NoticeKind.UNKNOWN_EVENT, "terminal_output", null), notice)
    }

    @Test
    fun a_sign_in_card_goes_away_when_its_auth_resolved_arrives() {
        val signIn =
            EventPayload.AuthRequired(
                id = "au_1",
                provider = "Example",
                kind = AuthKind.DEVICE_CODE,
                url = "https://login.example.com/device",
                code = "ABCD-1234",
            )
        val open = fold(opening + signIn)
        assertEquals(listOf("auth:au_1"), open.timelines.getValue("main").map { it.key })

        val cleared =
            fold(
                opening + signIn + agentMessage("msg_1", "Signed in.") +
                    EventPayload.AuthResolved("au_1", AuthOutcome.COMPLETED),
            )

        assertEquals(listOf("msg_1"), cleared.timelines.getValue("main").map { it.key })
        // The card is gone, but a sign-in browser still open on it learns how it ended.
        assertEquals(mapOf("au_1" to AuthOutcome.COMPLETED), cleared.authOutcomes)
    }

    @Test
    fun a_sign_in_notice_carries_the_host_and_callback_port_the_browser_needs() {
        val redirect =
            EventPayload.AuthRequired(
                id = "au_2",
                provider = "Example",
                kind = AuthKind.REDIRECT,
                url = "https://Login.Example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A49152%2Fcb",
                callbackPort = 49152,
            )
        val disguised = redirect.copy(id = "au_3", url = "https://login.example.com@evil.test/authorize")

        val notices =
            fold(opening + redirect + disguised)
                .timelines
                .getValue("main")
                .filterIsInstance<TimelineItem.Notice>()

        assertEquals(
            NoticeDetail.SignIn("au_2", "Example", AuthKind.REDIRECT, "login.example.com", null, 49152),
            notices[0].detail,
        )
        // A URL with user info names no host the card could show, so the card offers nothing to open.
        assertEquals(null, (notices[1].detail as NoticeDetail.SignIn).host)
    }

    @Test
    fun a_preview_stays_as_a_line_but_can_no_longer_be_opened_once_it_ends() {
        val preview =
            EventPayload.PreviewAvailable(
                "pv_1",
                "https://server.example.ts.net:8443/",
                "vite on port 5173",
                5173,
            )
        val other =
            EventPayload.PreviewAvailable(
                "pv_2",
                "https://server.example.ts.net:8444/",
                "node on port 3000",
                3000,
            )

        val ended = fold(opening + preview + other + EventPayload.PreviewEnded("pv_1"))

        val notices = ended.timelines.getValue("main").filterIsInstance<TimelineItem.Notice>()
        assertEquals(listOf("preview:pv_1", "preview:pv_2"), notices.map { it.key })
        assertEquals(listOf(null, "https://server.example.ts.net:8444/"), notices.map { it.url })
    }

    @Test
    fun only_a_port_the_previous_list_did_not_hold_adds_a_card() {
        val vite = OpenPort(5173, "node on port 5173")
        val api = OpenPort(8000, "python3 on port 8000")

        val state =
            fold(
                opening +
                    ports(vite) +
                    ports(vite, api) +
                    // A preview opening on a port it already listed is no new port.
                    ports(vite.copy(previewId = "pv_1"), api) +
                    ports(api) +
                    ports(api, vite),
            )

        val cards = state.timelines.getValue("main").filterIsInstance<TimelineItem.PortOpened>()
        assertEquals(listOf(5173 to 3L, 8000 to 4L, 5173 to 7L), cards.map { it.port to it.seq })
        assertEquals(listOf(api, vite), state.openPorts)
    }

    @Test
    fun replaying_port_changes_gives_the_same_ports_and_timeline() {
        // The first list arrives before the main thread, so its card waits and moves onto the main thread.
        val events =
            events(
                listOf(
                    EventPayload.SessionUpdated(session),
                    ports(OpenPort(5173, "node on port 5173")),
                    EventPayload.ThreadUpdated(thread("main", ThreadKind.MAIN)),
                    ports(OpenPort(5173, "node on port 5173"), OpenPort(8000, "python3 on port 8000")),
                ),
            )

        val once = SessionReducer.fold("ses_1", events)
        val again = SessionReducer.fold("ses_1", events)
        val replayed = events.fold(once) { state, event -> SessionReducer.reduce(state, event).state }

        assertEquals(once, again)
        assertEquals(once, replayed)
        assertEquals(
            listOf("port:2:5173", "port:4:8000"),
            once.timelines.getValue("main").map { it.key },
        )
    }

    @Test
    fun replaying_events_already_applied_changes_nothing() {
        val events =
            events(
                opening +
                    agentMessage(
                        "msg_1",
                        "Hi",
                        streaming = true,
                    ) + EventPayload.MessageDelta("msg_1", "main", "!"),
            )
        val once = SessionReducer.fold("ses_1", events)

        val twice = events.fold(once) { state, event -> SessionReducer.reduce(state, event).state }

        assertEquals(once, twice)
    }

    @Test
    fun an_event_past_the_next_seq_is_reported_as_a_gap_and_not_applied() {
        val state = fold(opening)

        val reduction = SessionReducer.reduce(state, Event("ses_1", 4, 0, agentMessage("msg_1", "Hi")))

        assertIs<Reduction.Gap>(reduction)
        assertEquals(state, reduction.state)
    }

    @Test
    fun the_working_subagents_are_the_subagent_threads_still_working_and_a_finished_one_leaves_the_list() {
        val state =
            fold(
                opening +
                    EventPayload.ThreadUpdated(thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")) +
                    EventPayload.ThreadUpdated(thread("sub-a2", ThreadKind.SUBAGENT, parent = "main")) +
                    EventPayload.ThreadUpdated(thread("pane-1", ThreadKind.WORKER, parent = "main")) +
                    EventPayload.ThreadUpdated(
                        thread("sub-a1", ThreadKind.SUBAGENT, parent = "main").copy(status = AgentState.DONE),
                    ),
            )

        assertEquals(listOf("sub-a2"), state.workingSubagents.map { it.id })
    }

    @Test
    fun each_thread_keeps_the_time_of_the_last_event_that_changed_it() {
        val payloads =
            opening +
                EventPayload.ThreadUpdated(thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")) +
                EventPayload.ThreadUpdated(thread("sub-a2", ThreadKind.SUBAGENT, parent = "main")) +
                agentMessage("msg_1", "Hi") +
                EventPayload.ThreadUpdated(
                    thread("sub-a1", ThreadKind.SUBAGENT, parent = "main").copy(status = AgentState.DONE),
                ) +
                // The same thread again, unchanged, is not new activity.
                EventPayload.ThreadUpdated(thread("sub-a2", ThreadKind.SUBAGENT, parent = "main"))
        val events = payloads.mapIndexed { index, payload -> Event("ses_1", index + 1L, (index + 1L) * 1_000, payload) }
        val last = events.size * 1_000L

        val state = SessionReducer.fold("ses_1", events)

        assertEquals(last - 1_000, state.threadActivityMs["sub-a1"], "its status change is its last activity")
        assertEquals(last - 3_000, state.threadActivityMs["sub-a2"], "a repeat that changes nothing is not activity")
        assertEquals(last - 2_000, state.threadActivityMs["main"], "the message on the main thread")
    }

    private fun ports(vararg ports: OpenPort) = EventPayload.SessionPortsChanged(ports.toList())

    @Test
    fun a_new_conversation_folds_the_old_chat_into_one_row_and_hides_the_old_subagents() {
        val log =
            events(
                opening +
                    agentMessage("old_1", "Mapped the repo.") +
                    EventPayload.ThreadUpdated(thread("sub_old", ThreadKind.SUBAGENT, parent = "main")) +
                    EventPayload.ThreadUpdated(thread("sub_deeper", ThreadKind.SUBAGENT, parent = "sub_old")) +
                    EventPayload.ThreadUpdated(thread("pane-1", ThreadKind.WORKER, parent = "main")) +
                    agentMessage("old_2", "Done.") +
                    EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR) +
                    agentMessage("new_1", "Fresh start.") +
                    EventPayload.ThreadUpdated(thread("sub_new", ThreadKind.SUBAGENT, parent = "main")),
            )
        val state = SessionReducer.fold("ses_1", log)

        val folded = state.chatTimeline("main", expanded = false)
        assertEquals(listOf("earlier:main", "new_1"), folded.map { it.key })
        assertEquals(2, (folded.first() as TimelineItem.EarlierConversation).messages)
        assertEquals(
            listOf("earlier:main", "old_1", "old_2", "new_1"),
            state.chatTimeline("main", expanded = true, state.readEarlier(log)).map { it.key },
        )

        fun tabs(hidden: Set<String>) =
            threadTabRow(state.threads, emptyMap(), "main", 0, showEarlier = true, hidden = hidden).shown.map { it.id }
        // A pane of its own is not the conversation's subagent, so it keeps its tab.
        assertEquals(listOf("main", "pane-1", "sub_new"), tabs(state.hiddenThreads(expandedAt = emptyMap())))
        val opened = mapOf("main" to state.conversationStarts.getValue("main"))
        assertEquals(state.threads.map { it.id }, tabs(state.hiddenThreads(opened)))
    }

    @Test
    fun a_conversation_that_starts_on_an_empty_thread_folds_nothing() {
        val state =
            fold(
                opening +
                    EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP) +
                    agentMessage("new_1", "Fresh start."),
            )

        assertEquals(listOf("new_1"), state.chatTimeline("main", expanded = false).map { it.key })
    }

    private fun fold(payloads: List<EventPayload>) = SessionReducer.fold("ses_1", events(payloads))

    private fun events(payloads: List<EventPayload>) =
        payloads.mapIndexed { index, payload -> Event("ses_1", index + 1L, 0, payload) }

    private fun thread(
        id: String,
        kind: ThreadKind,
        parent: String? = null,
    ) = AgentThread(id, "ses_1", parent, kind, id, AgentState.WORKING)

    private fun agentMessage(
        id: String,
        markdown: String,
        streaming: Boolean = false,
    ) = EventPayload.Message(id, "main", MessageRole.AGENT, listOf(ContentBlock.Markdown(markdown)), streaming)
}
