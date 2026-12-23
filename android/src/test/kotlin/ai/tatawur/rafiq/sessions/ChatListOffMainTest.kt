package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The chat list is built off the main thread, and only when what it shows changed (issue 169). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatListOffMainTest {
    private val main = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun message(
        key: String,
        seq: Long,
    ) = TimelineItem.Message(key, seq, MessageRole.AGENT, listOf(ContentBlock.Markdown(key)), isStreaming = false)

    private fun step(
        key: String,
        seq: Long,
    ) = TimelineItem.Tool(key, seq, ToolCallKind.COMMAND, "npm test", null, ToolCallStatus.COMPLETED, null)

    private val screen =
        testScreen().copy(timelines = mapOf("t-main" to listOf(message("hello", 1), step("s1", 2), step("s2", 3))))

    @Test
    fun a_new_event_is_built_into_rows_on_the_list_dispatcher_and_not_on_the_main_thread() =
        runTest(main) {
            val list = StandardTestDispatcher(testScheduler)
            val repository = FakeSessionRepository(screen)
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = list)
            backgroundScope.launch { viewModel.state.collect {} }
            runCurrent()
            assertEquals(
                listOf("message|hello", "steps:s1"),
                viewModel.state.value.rows
                    .map { it.listKey },
            )

            repository.screen.update { state ->
                val items = state.timelines.getValue("t-main") + step("s3", 4) + message("done", 5)
                state.copy(timelines = mapOf("t-main" to items))
            }

            // The main thread ran everything it was given, and the list is not built yet: that waits for the list
            // dispatcher.
            assertEquals(
                listOf("message|hello", "steps:s1"),
                viewModel.state.value.rows
                    .map { it.listKey },
            )
            runCurrent()
            val rows = viewModel.state.value.rows
            assertEquals(listOf("message|hello", "steps:s1", "message|done"), rows.map { it.listKey })
            assertEquals(3, (rows[1] as TimelineRow.Steps).tools.size)
        }

    @Test
    fun typing_a_draft_keeps_the_rows_already_built() =
        runTest(main) {
            val viewModel = SessionViewModel(FakeSessionRepository(screen), "s-1", listDispatcher = main)
            backgroundScope.launch { viewModel.state.collect {} }
            val rows = viewModel.state.value.rows

            viewModel.updateDraft("Run the tests")

            assertEquals("Run the tests", viewModel.state.value.draft)
            assertSame(rows, viewModel.state.value.rows, "a keystroke built the chat list again")
        }

    @Test
    fun updates_that_queue_behind_one_another_are_built_once_as_the_latest() =
        runTest(main) {
            val list = StandardTestDispatcher(testScheduler)
            val updates = Channel<SessionScreenState>(Channel.UNLIMITED)
            val repository =
                FakeSessionRepository(screen).apply { loads = updates.receiveAsFlow().map { SessionLoad.Ready(it) } }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = list)
            backgroundScope.launch { viewModel.state.collect {} }
            updates.send(screen)
            runCurrent()
            val built = viewModel.chatBuilds

            // Five streamed updates arrive while the list dispatcher is busy.
            val items = screen.timelines.getValue("t-main")
            repeat(5) { i ->
                updates.send(screen.copy(timelines = mapOf("t-main" to items + message("reply-$i", 10L + i))))
            }
            runCurrent()

            // The first is handed over as soon as it arrives. The four that queue behind it are built once, as the
            // latest, and not once each.
            assertEquals(built + 2, viewModel.chatBuilds, "each queued update built the list")
            assertEquals(
                "message|reply-4",
                viewModel.state.value.rows
                    .last()
                    .listKey,
            )
        }
}
