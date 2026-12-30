package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.protocol.TurnPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * The open thread's chat list is built only when what it shows changed. While a subagent works, its tokens and the
 * turn's progress arrive many times a second, and each one used to build the main thread's rows again and hand the
 * screen a new list to draw.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatListRebuildTest {
    private val main = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private var seq = 0L

    private val subagent =
        AgentThread(SUB, LongChat.SESSION_ID, LongChat.MAIN, ThreadKind.SUBAGENT, "Test writer", AgentState.WORKING)

    private fun event(payload: EventPayload) = Event(LongChat.SESSION_ID, ++seq, 0, payload)

    private fun reply(
        id: String,
        threadId: String,
    ) = EventPayload.Message(id, threadId, MessageRole.AGENT, listOf(ContentBlock.Markdown("Looking")), true)

    @Test
    fun a_subagent_token_and_a_turns_progress_leave_the_open_threads_rows_as_they_were() =
        runTest(main) {
            val events =
                LongChat.events(EVENTS).onEach { seq = it.seq } +
                    event(EventPayload.ThreadUpdated(subagent))
            var state = SessionReducer.fold(LongChat.SESSION_ID, events)
            state = SessionReducer.reduce(state, event(reply("sub-reply", SUB))).state
            val repository = FakeSessionRepository(state)
            val viewModel = SessionViewModel(repository, LongChat.SESSION_ID, listDispatcher = main)
            backgroundScope.launch { viewModel.state.collect {} }
            val before = viewModel.state.value
            val builds = viewModel.chatBuilds

            for (payload in listOf(
                EventPayload.MessageDelta("sub-reply", SUB, " at the tests"),
                EventPayload.TurnProgress(LongChat.MAIN, TurnPhase.RUNNING_STEP, "Reading the tests"),
                EventPayload.MessageDelta("sub-reply", SUB, " again"),
            )) {
                state = SessionReducer.reduce(state, event(payload)).state
                repository.screen.value = state
            }

            val after = viewModel.state.value
            assertEquals(3, after.screen.lastSeq - before.screen.lastSeq, "the events reached the view")
            assertEquals(builds, viewModel.chatBuilds, "an event of another thread built the open thread's chat")
            assertSame(before.rows, after.rows)
            assertSame(before.answering, after.answering)
        }

    @Test
    fun a_token_of_the_open_thread_builds_its_rows_again_and_keeps_the_rows_that_did_not_change() =
        runTest(main) {
            var state = SessionReducer.fold(LongChat.SESSION_ID, LongChat.events(EVENTS))
            val repository = FakeSessionRepository(state)
            val viewModel = SessionViewModel(repository, LongChat.SESSION_ID, listDispatcher = main)
            backgroundScope.launch { viewModel.state.collect {} }
            val before = viewModel.state.value.rows

            state = SessionReducer.reduce(state, LongChat.token(state)).state
            repository.screen.value = state

            val after = viewModel.state.value.rows
            assertNotSame(before.last(), after.last(), "the streaming reply's row shows its new text")
            assertEquals(before.size, after.size)
            before.dropLast(1).zip(after.dropLast(1)).forEachIndexed { index, (was, now) ->
                assertSame(was, now, "row $index was made again")
            }
        }

    @Test
    fun the_view_model_finds_the_row_of_the_pinned_approval() =
        runTest(main) {
            val card = approval("a1", toolCallId = "t2")
            val screen =
                testScreen(approvals = listOf(card)).copy(
                    timelines =
                        mapOf(
                            "t-main" to
                                listOf(
                                    TimelineItem.Message("m1", 1, MessageRole.USER, emptyList(), isStreaming = false),
                                    tool("t1", 2),
                                    tool("t3", 3),
                                    tool("t2", 4, card),
                                ),
                        ),
                )
            val viewModel = SessionViewModel(FakeSessionRepository(screen), "s-1", listDispatcher = main)
            backgroundScope.launch { viewModel.state.collect {} }

            // The message, the two steps as one card, then the step that asks.
            assertEquals(2, viewModel.state.value.pinnedRow)
        }

    // A port that closes changes only the open ports, not the timeline, and its card from an earlier conversation
    // must then fold.
    @Test
    fun a_port_that_closes_folds_its_card_from_an_earlier_conversation() =
        runTest(main) {
            val card = TimelineItem.PortOpened("port-3000", 2, 3000, "web")
            val reply = TimelineItem.Message("new", 6, MessageRole.AGENT, emptyList(), isStreaming = false)
            val screen =
                testScreen().copy(
                    timelines = mapOf("t-main" to listOf(card, reply)),
                    conversationStarts = mapOf("t-main" to 5),
                    openPorts = listOf(OpenPort(3000, "web")),
                )
            val repository = FakeSessionRepository(screen)
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = main)
            backgroundScope.launch { viewModel.state.collect {} }
            assertEquals(
                listOf("port|port-3000", "message|new"),
                viewModel.state.value.rows
                    .map { it.listKey },
            )

            repository.screen.value = screen.copy(openPorts = emptyList())

            assertEquals(
                listOf("earlier|earlier:t-main", "message|new"),
                viewModel.state.value.rows
                    .map { it.listKey },
            )
        }

    private fun tool(
        key: String,
        seq: Long,
        approval: ApprovalCard? = null,
    ) = TimelineItem.Tool(key, seq, ToolCallKind.COMMAND, "npm test", null, ToolCallStatus.PENDING, approval)

    private fun approval(
        id: String,
        toolCallId: String,
    ) = ApprovalCard(id, "s-1", "t-main", toolCallId, "Run it?", emptyList(), expiresAtMs = null)

    private companion object {
        const val EVENTS = 2_000
        const val SUB = "sub-1"
    }
}
