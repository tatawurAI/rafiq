package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EchoState
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.NoticeKind
import ai.tatawur.rafiq.client.PRESUMED_LOST
import ai.tatawur.rafiq.client.PixelSize
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.LinkTarget
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.SendRefusal
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SessionViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val approval =
        ApprovalCard(
            id = "a-1",
            sessionId = "s-1",
            threadId = "t-main",
            toolCallId = "c-1",
            description = "Run the tests?",
            options = listOf(ApprovalOption("once", ApprovalOptionKind.ALLOW_ONCE, "Allow once")),
            expiresAtMs = null,
        )

    @Test
    fun a_busy_bridge_keeps_your_draft_and_says_the_agent_is_still_working() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen()).apply { promptResult = CommandResult.Busy }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("Run the tests")
            viewModel.send()

            assertEquals("Run the tests", viewModel.state.value.draft)
            assertEquals(Feedback.StillWorking, viewModel.state.value.feedback)
        }

    @Test
    fun a_sent_prompt_clears_the_draft_without_echoing_it_into_the_timeline() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("  Run the tests ")
            viewModel.send()

            assertEquals(listOf("Run the tests"), repository.prompts)
            assertEquals("", viewModel.state.value.draft)
            assertTrue(
                viewModel.state.value.timeline
                    .isEmpty(),
                "the message appears only when the bridge sends it back",
            )
        }

    @Test
    fun an_old_finished_subagent_waits_behind_earlier_until_you_tap_it() =
        runTest(dispatcher) {
            val now = 60 * 60_000L
            val done = ThreadTab("t-old", "t-main", ThreadKind.SUBAGENT, "Test writer", AgentState.DONE, 0)
            val state =
                testScreen().let {
                    it.copy(
                        threads = listOf(it.threads.first(), done),
                        threadActivityMs = mapOf("t-main" to now, "t-old" to now - 30 * 60_000L),
                    )
                }
            val viewModel =
                SessionViewModel(FakeSessionRepository(state), "s-1", nowMs = { now }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            assertEquals(
                listOf("t-main"),
                viewModel.state.value.tabs
                    .map { it.id },
            )
            assertEquals(1, viewModel.state.value.earlierTabs)

            viewModel.showEarlierTabs()

            assertEquals(
                listOf("t-main", "t-old"),
                viewModel.state.value.tabs
                    .map { it.id },
            )
            assertEquals(0, viewModel.state.value.earlierTabs)
        }

    @Test
    fun the_ten_minutes_run_on_your_servers_clock_however_far_off_your_phones_is() =
        runTest(dispatcher) {
            val serverNow = 60 * 60_000L
            val hour = 60 * 60_000L

            fun sub(id: String) = ThreadTab(id, "t-main", ThreadKind.SUBAGENT, id, AgentState.DONE, 0)
            val state =
                testScreen().let {
                    it.copy(
                        threads = listOf(it.threads.first(), sub("t-old"), sub("t-recent")),
                        threadActivityMs =
                            mapOf(
                                "t-main" to serverNow,
                                "t-old" to serverNow - 30 * 60_000L,
                                "t-recent" to serverNow - 5 * 60_000L,
                            ),
                    )
                }
            for (phoneNow in listOf(serverNow - hour, serverNow + hour)) {
                val viewModel =
                    SessionViewModel(
                        FakeSessionRepository(state),
                        "s-1",
                        nowMs = { phoneNow },
                        listDispatcher = dispatcher,
                    )
                val collecting = backgroundScope.launch { viewModel.state.collect {} }

                assertEquals(
                    listOf("t-main", "t-recent"),
                    viewModel.state.value.tabs
                        .map { it.id },
                    "phone at $phoneNow",
                )
                assertEquals(1, viewModel.state.value.earlierTabs, "phone at $phoneNow")
                collecting.cancel()
            }
        }

    private val picture = PreparedImage(byteArrayOf(1, 2, 3), "image/png", PixelSize(1, 1))

    @Test
    fun an_image_alone_is_uploaded_then_sent_by_its_id_and_both_clear_once_taken() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel = SessionViewModel(repository, "s-1", images = { picture }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.attachImage("content://media/picker/0/1")
            assertTrue(viewModel.state.value.canSend, "an image is enough to send")
            viewModel.send()

            assertEquals(1, repository.uploads.size)
            assertEquals(listOf(""), repository.prompts)
            assertEquals(listOf(listOf("img-1")), repository.promptImageIds)
            assertEquals(null, viewModel.state.value.attachment)
        }

    @Test
    fun a_refused_upload_sends_no_prompt_and_keeps_the_image_and_the_draft() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen()).apply {
                    uploadResult = CommandResult.Failed(ImageErrorCodes.IMAGE_TOO_LARGE, "Too large.")
                }
            val viewModel = SessionViewModel(repository, "s-1", images = { picture }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.attachImage("content://media/picker/0/1")
            viewModel.updateDraft("What is wrong here?")
            viewModel.send()

            assertEquals(emptyList(), repository.prompts)
            assertEquals(picture, viewModel.state.value.attachment)
            assertEquals("What is wrong here?", viewModel.state.value.draft)
            assertEquals(Feedback.Failed("Too large."), viewModel.state.value.feedback)
        }

    @Test
    fun an_image_that_cannot_be_read_says_so_and_keeps_what_was_attached() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            var next: PreparedImage? = picture
            val viewModel = SessionViewModel(repository, "s-1", images = { next }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.attachImage("content://media/picker/0/1")
            next = null
            viewModel.attachImage("content://clipboard/broken")

            assertEquals(picture, viewModel.state.value.attachment)
            assertEquals(Feedback.ImageUnreadable, viewModel.state.value.feedback)
        }

    @Test
    fun an_answered_approval_stays_disabled_until_the_repository_drops_it() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen(AgentState.WAITING_ON_YOU, listOf(approval)))
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.approve("a-1", "once")
            assertEquals(setOf("a-1"), viewModel.state.value.answering)
            assertEquals(approval, viewModel.state.value.pinned)

            repository.screen.update { it.copy(openApprovals = emptyList()) }
            assertEquals(emptySet(), viewModel.state.value.answering)
            assertEquals(null, viewModel.state.value.pinned)
        }

    @Test
    fun a_failed_answer_enables_the_approval_again() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen(AgentState.WAITING_ON_YOU, listOf(approval))).apply {
                    approveResult = CommandResult.Offline
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.approve("a-1", "once")

            assertEquals(emptySet(), viewModel.state.value.answering)
            assertEquals(Feedback.Offline, viewModel.state.value.feedback)
        }

    // 409 approval_gone: someone answered on another device or the approval was cancelled.
    @Test
    fun an_approval_the_bridge_says_is_gone_stays_disabled_until_its_resolution_clears_it() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen(AgentState.WAITING_ON_YOU, listOf(approval))).apply {
                    approveResult = CommandResult.Gone
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.approve("a-1", "once")

            assertEquals(setOf("a-1"), viewModel.state.value.answering)
            assertEquals(Feedback.AlreadyAnswered, viewModel.state.value.feedback)

            repository.screen.update { it.copy(openApprovals = emptyList()) }
            assertEquals(emptySet(), viewModel.state.value.answering)
        }

    @Test
    fun the_view_falls_back_to_the_main_thread_when_the_open_tab_disappears() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.selectThread("t-help")
            assertEquals(
                "t-help",
                viewModel.state.value.selectedThread
                    ?.id,
            )

            repository.screen.update { it.copy(threads = it.threads.take(1)) }
            assertEquals(
                "t-main",
                viewModel.state.value.selectedThread
                    ?.id,
            )
        }

    @Test
    fun a_prompt_to_a_session_in_tmux_goes_exactly_as_typed_and_shows_until_the_agent_has_it() =
        runTest(dispatcher) {
            // The agent is busy: in tmux your server queues the prompt instead of refusing it.
            val repository = FakeSessionRepository(testScreen(mainStatus = AgentState.WORKING, inTmux = true))
            val viewModel = SessionViewModel(repository, "s-1", newClientId = { "c-1" }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft(" !ls -la ")
            viewModel.send()

            assertEquals(listOf(" !ls -la "), repository.prompts)
            assertEquals(listOf<String?>("c-1"), repository.clientIds)
            assertEquals(
                listOf(EchoState.SENT),
                viewModel.state.value.echoes
                    .map { it.state },
            )

            repository.screen.update { it.copy(deliveries = mapOf("c-1" to delivery(DeliveryState.QUEUED))) }
            assertEquals(
                listOf(EchoState.QUEUED),
                viewModel.state.value.echoes
                    .map { it.state },
            )

            repository.screen.update { it.copy(deliveries = mapOf("c-1" to delivery(DeliveryState.DELIVERED))) }
            assertEquals(emptyList(), viewModel.state.value.echoes)
        }

    @Test
    fun a_refused_send_keeps_your_draft_and_says_why_in_the_composer() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen(inTmux = true)).apply {
                    promptResult = CommandResult.Failed(SendRefusal.INPUT_NOT_EMPTY, "Half-typed text.")
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("/compact")
            viewModel.send()

            val state = viewModel.state.value
            assertEquals("/compact", state.draft)
            assertEquals(ComposerRefusal(SendRefusal.INPUT_NOT_EMPTY, "Half-typed text."), state.refusal)
            assertEquals(null, state.feedback)
            assertEquals(emptyList(), state.echoes)
            assertEquals(false, state.offerHooks)
        }

    @Test
    fun a_send_refused_for_missing_hooks_offers_the_hook_setup() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen(inTmux = true)).apply {
                    promptResult = CommandResult.Failed(SendRefusal.HOOKS_NOT_INSTALLED, "No hooks.")
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("Run the tests")
            viewModel.send()

            assertTrue(viewModel.state.value.offerHooks)
        }

    @Test
    fun a_prompt_still_queued_when_the_socket_reconnects_shows_as_maybe_lost_until_it_is_delivered() =
        runTest(dispatcher) {
            // Your server holds its queue in memory, so a restart would leave "Queued" forever.
            val repository = FakeSessionRepository(testScreen(inTmux = true))
            val viewModel = SessionViewModel(repository, "s-1", newClientId = { "c-1" }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.updateDraft("Then update the README")
            viewModel.send()
            repository.screen.update { it.copy(deliveries = mapOf("c-1" to delivery(DeliveryState.QUEUED))) }

            repository.link.value = ConnectionState.Offline(retryAtMs = null)
            assertEquals(
                EchoState.QUEUED,
                viewModel.state.value.echoes
                    .single()
                    .state,
            )
            repository.link.value = ConnectionState.Live

            val echo =
                viewModel.state.value.echoes
                    .single()
            assertEquals(EchoState.NOT_DELIVERED, echo.state)
            assertEquals(PRESUMED_LOST, echo.code)

            // Your server kept it after all: the later state wins.
            repository.screen.update { it.copy(deliveries = mapOf("c-1" to delivery(DeliveryState.DELIVERED))) }
            assertEquals(emptyList(), viewModel.state.value.echoes)
        }

    @Test
    fun a_prompt_sent_long_ago_with_no_word_since_shows_as_maybe_lost_at_a_reconnect() =
        runTest(dispatcher) {
            var now = 0L
            val repository = FakeSessionRepository(testScreen(inTmux = true))
            val viewModel =
                SessionViewModel(repository, "s-1", { "c-${now / 1_000}" }, { now }, listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.updateDraft("First")
            viewModel.send()
            now = 9_000
            viewModel.updateDraft("Second")
            viewModel.send()

            now = 11_000
            repository.link.value = ConnectionState.Offline(retryAtMs = null)
            repository.link.value = ConnectionState.Live

            // Only the one older than ten seconds is presumed lost; the recent one may still land.
            assertEquals(
                listOf(EchoState.NOT_DELIVERED, EchoState.SENT),
                viewModel.state.value.echoes
                    .map { it.state },
            )
            repository.screen.update {
                it.copy(deliveries = mapOf("c-0" to delivery(DeliveryState.DELIVERED).copy(clientId = "c-0")))
            }
            assertEquals(
                listOf("c-9"),
                viewModel.state.value.echoes
                    .map { it.clientId },
            )
        }

    private fun delivery(state: DeliveryState) = EventPayload.PromptDelivery("c-1", "t-main", state)
}
