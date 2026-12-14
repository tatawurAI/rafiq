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

    private class FakeRepository(
        initial: SessionScreenState,
    ) : SessionRepository {
        val screen = MutableStateFlow(initial)
        var promptResult: CommandResult<Unit> = CommandResult.Ok(Unit)
        var approveResult: CommandResult<Unit> = CommandResult.Ok(Unit)
        val prompts = mutableListOf<String>()
        val clientIds = mutableListOf<String?>()
        val promptImageIds = mutableListOf<List<String>>()
        var uploadResult: CommandResult<UploadedImage> = CommandResult.Ok(UploadedImage("img-1", "image/png", 3, 1))
        val uploads = mutableListOf<ByteArray>()
        var openPortResult: CommandResult<PortOpen> = CommandResult.NotFound
        val openPortResults = ArrayDeque<CommandResult<PortOpen>>()

        // Answers held until the test completes them, one per call, before openPortResults.
        val openPortGates = ArrayDeque<CompletableDeferred<CommandResult<PortOpen>>>()
        val openedPorts = mutableListOf<Int>()
        var closeResult: CommandResult<Unit> = CommandResult.Ok(Unit)
        val closedPreviews = mutableListOf<String>()

        val link = MutableStateFlow<ConnectionState>(ConnectionState.Live)
        override val connection: StateFlow<ConnectionState> = link

        override fun sessions(): Flow<List<SessionListItem>> =
            screen.map { state -> listOfNotNull(state.session?.let { SessionListItem(it, null, state.openApprovals) }) }

        override fun session(sessionId: String): Flow<SessionScreenState> = screen

        override suspend fun agents(): CommandResult<List<String>> = CommandResult.Ok(emptyList())

        override suspend fun createSession(
            agent: String,
            projectPath: String,
            title: String?,
            modeId: String?,
        ): CommandResult<Session> = CommandResult.NotFound

        override suspend fun setMode(
            sessionId: String,
            modeId: String,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun projects(): CommandResult<ProjectsOverview> = CommandResult.NotFound

        override suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing> = CommandResult.NotFound

        override suspend fun prompt(
            sessionId: String,
            text: String,
            clientId: String?,
            imageIds: List<String>,
        ): CommandResult<Unit> {
            prompts += text
            clientIds += clientId
            promptImageIds += imageIds
            return promptResult
        }

        override suspend fun uploadImage(
            sessionId: String,
            bytes: ByteArray,
            mimeType: String,
        ): CommandResult<UploadedImage> {
            uploads += bytes
            return uploadResult
        }

        override suspend fun cancel(
            sessionId: String,
            threadId: String,
        ): CommandResult<Unit> = CommandResult.Ok(Unit)

        override suspend fun approve(
            approvalId: String,
            optionId: String,
            answers: Map<String, String>?,
        ): CommandResult<Unit> = approveResult

        override suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview> = CommandResult.NotFound

        override suspend fun installHooks(
            sessionId: String,
            previewHash: String,
            addGitExclude: Boolean,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun removeHooks(
            sessionId: String,
            previewHash: String,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun terminalHistory(
            sessionId: String,
            window: Int?,
            lines: Int,
        ): CommandResult<TerminalHistory> = CommandResult.NotFound

        override suspend fun postAuthCallback(
            authId: String,
            url: String,
        ): CommandResult<AuthCallbackResponse> = CommandResult.NotFound

        override suspend fun openPort(
            sessionId: String,
            port: Int,
        ): CommandResult<PortOpen> {
            openedPorts += port
            return openPortGates.removeFirstOrNull()?.await() ?: openPortResults.removeFirstOrNull() ?: openPortResult
        }

        override suspend fun closePreview(previewId: String): CommandResult<Unit> {
            closedPreviews += previewId
            return closeResult
        }

        override suspend fun startSignIn(
            sessionId: String,
            url: String,
        ): CommandResult<SignInStart> = CommandResult.NotFound

        override suspend fun openPreview(previewId: String): CommandResult<PreviewOpenResponse> = CommandResult.NotFound
    }

    private fun screen(
        mainStatus: AgentState = AgentState.DONE,
        approvals: List<ApprovalCard> = emptyList(),
        inTmux: Boolean = false,
    ) = SessionScreenState(
        sessionId = "s-1",
        session =
            Session("s-1", "claude-code", "/srv/weather-app", "weather-app", mainStatus, 0, 0, terminal = inTmux),
        threads =
            listOf(
                ThreadTab("t-main", null, ThreadKind.MAIN, "Main", mainStatus, approvals.size),
                ThreadTab("t-help", "t-main", ThreadKind.SUBAGENT, "Test writer", AgentState.WORKING, 0),
            ),
        openApprovals = approvals,
    )

    @Test
    fun a_busy_bridge_keeps_your_draft_and_says_the_agent_is_still_working() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen()).apply { promptResult = CommandResult.Busy }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("Run the tests")
            viewModel.send()

            assertEquals("Run the tests", viewModel.state.value.draft)
            assertEquals(Feedback.StillWorking, viewModel.state.value.feedback)
        }

    @Test
    fun a_sent_prompt_clears_the_draft_without_echoing_it_into_the_timeline() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1")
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

    private val preview = PortPreviewResponse("pv-1", "https://server.example.ts.net:8443", "node on port 5173", 5173)

    /** The preview's card, as its `preview_available` event adds it to the session. [url] is null once it ended. */
    private fun SessionScreenState.withPreviewCard(url: String? = preview.url): SessionScreenState {
        val notice =
            TimelineItem.Notice(
                "preview:${preview.id}",
                1,
                NoticeKind.PREVIEW,
                preview.label,
                url,
                NoticeDetail.Preview(preview.id, preview.label, preview.port),
            )
        return copy(timelines = mapOf("t-main" to listOf(notice)))
    }

    // Two previews last used at the same time, and a newer one. The tie goes to the lower id.
    private val busy =
        PortOpen.SlotsBusy(
            listOf(
                BusyPreview("pv-newer", "s-2", 3000, "node on port 3000", 2_000),
                BusyPreview("pv-old-b", "s-3", 4000, "python3 on port 4000", 1_000),
                BusyPreview("pv-old-a", "s-3", 4001, "ruby on port 4001", 1_000),
            ),
        )

    @Test
    fun an_opened_port_opens_its_preview_once_the_preview_is_in_the_session() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen()).apply {
                    openPortResult =
                        CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            // The preview browser reads the preview from the session, so nothing opens before its event arrives.
            assertEquals(null, viewModel.state.value.previewToOpen)

            repository.screen.update { it.withPreviewCard() }
            assertEquals(listOf(5173), repository.openedPorts)
            assertEquals("pv-1", viewModel.state.value.previewToOpen)

            viewModel.previewOpened()
            assertEquals(null, viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_preview_that_never_reaches_the_session_says_so_and_does_not_open_later() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen()).apply {
                    openPortResult =
                        CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            testScheduler.advanceTimeBy(14.seconds)
            assertEquals(null, viewModel.state.value.feedback)

            testScheduler.advanceTimeBy(2.seconds)
            assertEquals(PreviewNotOpenedFeedback, viewModel.state.value.feedback)

            // The wait has ended: a preview arriving now does not pop open on its own.
            repository.screen.update { it.withPreviewCard() }
            assertEquals(null, viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_port_with_a_preview_opens_it_again_without_a_new_claim() =
        runTest(dispatcher) {
            val ports = listOf(OpenPort(5173, preview.label, previewId = preview.id))
            val repository = FakeRepository(screen().copy(openPorts = ports).withPreviewCard())
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(emptyList(), repository.openedPorts)
            assertEquals("pv-1", viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_second_tap_while_a_port_opens_does_not_open_the_preview_twice() =
        runTest(dispatcher) {
            val first = CompletableDeferred<CommandResult<PortOpen>>()
            val second = CompletableDeferred<CommandResult<PortOpen>>()
            val repository =
                FakeRepository(screen().withPreviewCard()).apply {
                    openPortGates += first
                    openPortGates += second
                }
            val viewModel = SessionViewModel(repository, "s-1")
            // Stands in for the screen: it opens each preview it is handed, then reports it opened.
            val browserOpened = mutableListOf<String>()
            backgroundScope.launch {
                viewModel.state.collect { state ->
                    state.previewToOpen?.let {
                        browserOpened += it
                        viewModel.previewOpened()
                    }
                }
            }

            viewModel.openPort(5173)
            viewModel.openPort(5173)
            first.complete(CommandResult.Ok(PortOpen.Opened(preview)))
            second.complete(CommandResult.Ok(PortOpen.Opened(preview)))

            assertEquals(listOf("pv-1"), browserOpened)
            assertEquals(listOf(5173), repository.openedPorts)
        }

    @Test
    fun a_new_open_cancels_the_wait_for_the_last_one() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen()).apply {
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                    openPortResults += CommandResult.NotFound
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            viewModel.openPort(8000)
            // The first preview arrives after you moved on to another port: it must not open.
            repository.screen.update { it.withPreviewCard() }

            assertEquals(null, viewModel.state.value.previewToOpen)
            assertEquals(PortGoneFeedback, viewModel.state.value.feedback)
        }

    @Test
    fun open_again_on_a_preview_that_ended_claims_a_new_one_at_once() =
        runTest(dispatcher) {
            val ports = listOf(OpenPort(5173, preview.label, previewId = preview.id))
            val repository =
                FakeRepository(screen().copy(openPorts = ports).withPreviewCard(url = null)).apply {
                    openPortResult = CommandResult.Ok(busy)
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(listOf(5173), repository.openedPorts)
            assertEquals(ClosePreviewPrompt(5173, busy.previews[2]), viewModel.state.value.closePrompt)
        }

    @Test
    fun a_close_that_fails_says_why_and_opens_nothing() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen()).apply {
                    openPortResult = CommandResult.Ok(busy)
                    closeResult = CommandResult.Offline
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.closeAndOpen()

            assertEquals(listOf("pv-old-a"), repository.closedPreviews)
            assertEquals(listOf(8000), repository.openedPorts)
            assertEquals(Feedback.Offline, viewModel.state.value.feedback)
        }

    @Test
    fun a_preview_your_server_no_longer_knows_counts_as_closed_and_the_port_opens() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen().withPreviewCard()).apply {
                    openPortResults += CommandResult.Ok(busy)
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                    closeResult = CommandResult.NotFound
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.closeAndOpen()

            assertEquals(listOf(8000, 8000), repository.openedPorts)
            assertEquals("pv-1", viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_tapped_localhost_link_opens_through_the_port_cards_path() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.links.onTap("http://localhost:5173/")
            assertEquals(emptyList(), repository.openedPorts)
            viewModel.links.confirm()

            assertEquals(listOf(5173), repository.openedPorts)
        }

    @Test
    fun a_tapped_link_to_your_server_reaches_nothing() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com")

            viewModel.links.onTap("http://studio.example.com:5173/")
            viewModel.links.confirm()

            assertEquals(emptyList(), repository.openedPorts)
        }

    @Test
    fun a_port_the_session_no_longer_has_says_so_and_opens_nothing() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(PortGoneFeedback, viewModel.state.value.feedback)
            assertEquals(null, viewModel.state.value.previewToOpen)
        }

    @Test
    fun an_old_finished_subagent_waits_behind_earlier_until_you_tap_it() =
        runTest(dispatcher) {
            val now = 60 * 60_000L
            val done = ThreadTab("t-old", "t-main", ThreadKind.SUBAGENT, "Test writer", AgentState.DONE, 0)
            val state =
                screen().let {
                    it.copy(
                        threads = listOf(it.threads.first(), done),
                        threadActivityMs = mapOf("t-main" to now, "t-old" to now - 30 * 60_000L),
                    )
                }
            val viewModel = SessionViewModel(FakeRepository(state), "s-1", nowMs = { now })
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
                screen().let {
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
                val viewModel = SessionViewModel(FakeRepository(state), "s-1", nowMs = { phoneNow })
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

    @Test
    fun a_gone_session_and_an_old_bridge_say_what_they_are_not_that_the_port_went_away() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            repository.openPortResult = CommandResult.Failed("session_not_found", "No such session.")
            viewModel.openPort(5173)
            assertEquals(Feedback.NotFound, viewModel.state.value.feedback)

            repository.openPortResult = CommandResult.Failed("http_404", "The bridge answered with HTTP 404.")
            viewModel.openPort(5173)
            assertEquals(Feedback.Failed("The bridge answered with HTTP 404."), viewModel.state.value.feedback)
        }

    @Test
    fun busy_slots_ask_to_close_the_least_recently_used_preview_and_yes_closes_it_then_opens() =
        runTest(dispatcher) {
            val repository =
                FakeRepository(screen()).apply {
                    openPortResults += CommandResult.Ok(busy)
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            assertEquals(ClosePreviewPrompt(5173, busy.previews[2]), viewModel.state.value.closePrompt)
            assertEquals(emptyList(), repository.closedPreviews, "nothing closes before you answer")

            viewModel.closeAndOpen()
            repository.screen.update { it.withPreviewCard() }

            assertEquals(listOf("pv-old-a"), repository.closedPreviews)
            assertEquals(listOf(5173, 5173), repository.openedPorts)
            assertEquals(null, viewModel.state.value.closePrompt)
            assertEquals("pv-1", viewModel.state.value.previewToOpen)
        }

    @Test
    fun no_on_the_close_prompt_closes_nothing_and_opens_nothing() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen()).apply { openPortResult = CommandResult.Ok(busy) }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.keepPreviews()

            assertEquals(null, viewModel.state.value.closePrompt)
            assertEquals(emptyList(), repository.closedPreviews)
            assertEquals(listOf(8000), repository.openedPorts)
            assertEquals(null, viewModel.state.value.feedback)
        }

    @Test
    fun slots_still_busy_after_a_close_say_so_and_ask_nothing_more() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen()).apply { openPortResult = CommandResult.Ok(busy) }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.closeAndOpen()

            assertEquals(listOf("pv-old-a"), repository.closedPreviews)
            assertEquals(listOf(8000, 8000), repository.openedPorts)
            assertEquals(null, viewModel.state.value.closePrompt)
            assertEquals(SlotsBusyFeedback, viewModel.state.value.feedback)
        }

    private val picture = PreparedImage(byteArrayOf(1, 2, 3), "image/png", PixelSize(1, 1))

    @Test
    fun an_image_alone_is_uploaded_then_sent_by_its_id_and_both_clear_once_taken() =
        runTest(dispatcher) {
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1", images = { picture })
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
                FakeRepository(screen()).apply {
                    uploadResult = CommandResult.Failed(ImageErrorCodes.IMAGE_TOO_LARGE, "Too large.")
                }
            val viewModel = SessionViewModel(repository, "s-1", images = { picture })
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
            val repository = FakeRepository(screen())
            var next: PreparedImage? = picture
            val viewModel = SessionViewModel(repository, "s-1", images = { next })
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
            val repository = FakeRepository(screen(AgentState.WAITING_ON_YOU, listOf(approval)))
            val viewModel = SessionViewModel(repository, "s-1")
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
                FakeRepository(screen(AgentState.WAITING_ON_YOU, listOf(approval))).apply {
                    approveResult = CommandResult.Offline
                }
            val viewModel = SessionViewModel(repository, "s-1")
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
                FakeRepository(screen(AgentState.WAITING_ON_YOU, listOf(approval))).apply {
                    approveResult = CommandResult.Gone
                }
            val viewModel = SessionViewModel(repository, "s-1")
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
            val repository = FakeRepository(screen())
            val viewModel = SessionViewModel(repository, "s-1")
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
            val repository = FakeRepository(screen(mainStatus = AgentState.WORKING, inTmux = true))
            val viewModel = SessionViewModel(repository, "s-1", newClientId = { "c-1" })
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
                FakeRepository(screen(inTmux = true)).apply {
                    promptResult = CommandResult.Failed(SendRefusal.INPUT_NOT_EMPTY, "Half-typed text.")
                }
            val viewModel = SessionViewModel(repository, "s-1")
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
                FakeRepository(screen(inTmux = true)).apply {
                    promptResult = CommandResult.Failed(SendRefusal.HOOKS_NOT_INSTALLED, "No hooks.")
                }
            val viewModel = SessionViewModel(repository, "s-1")
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.updateDraft("Run the tests")
            viewModel.send()

            assertTrue(viewModel.state.value.offerHooks)
        }

    @Test
    fun a_prompt_still_queued_when_the_socket_reconnects_shows_as_maybe_lost_until_it_is_delivered() =
        runTest(dispatcher) {
            // Your server holds its queue in memory, so a restart would leave "Queued" forever.
            val repository = FakeRepository(screen(inTmux = true))
            val viewModel = SessionViewModel(repository, "s-1", newClientId = { "c-1" })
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
            val repository = FakeRepository(screen(inTmux = true))
            val viewModel = SessionViewModel(repository, "s-1", { "c-${now / 1_000}" }, { now })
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
