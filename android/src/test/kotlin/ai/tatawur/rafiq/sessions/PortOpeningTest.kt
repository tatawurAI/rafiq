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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Opening a port: a claim on a preview slot, the busy-slot question, the path a preview lands at, and the Previews
 * sheet's address field.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PortOpeningTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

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
                FakeSessionRepository(testScreen()).apply {
                    openPortResult =
                        CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            // The preview browser reads the preview from the session, so nothing opens before its event arrives.
            assertEquals(null, viewModel.state.value.previewToOpen)

            repository.screen.update { it.withPreviewCard() }
            assertEquals(listOf(5173), repository.openedPorts)
            assertEquals(PreviewToOpen("pv-1"), viewModel.state.value.previewToOpen)

            viewModel.previewOpened()
            assertEquals(null, viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_preview_that_never_reaches_the_session_says_so_and_does_not_open_later() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen()).apply {
                    openPortResult =
                        CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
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
            val repository = FakeSessionRepository(testScreen().copy(openPorts = ports).withPreviewCard())
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(emptyList(), repository.openedPorts)
            assertEquals(PreviewToOpen("pv-1"), viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_second_tap_while_a_port_opens_does_not_open_the_preview_twice() =
        runTest(dispatcher) {
            val first = CompletableDeferred<CommandResult<PortOpen>>()
            val second = CompletableDeferred<CommandResult<PortOpen>>()
            val repository =
                FakeSessionRepository(testScreen().withPreviewCard()).apply {
                    openPortGates += first
                    openPortGates += second
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            // Stands in for the screen: it opens each preview it is handed, then reports it opened.
            val browserOpened = mutableListOf<String>()
            backgroundScope.launch {
                viewModel.state.collect { state ->
                    state.previewToOpen?.let {
                        browserOpened += it.previewId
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
                FakeSessionRepository(testScreen()).apply {
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                    openPortResults += CommandResult.NotFound
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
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
                FakeSessionRepository(testScreen().copy(openPorts = ports).withPreviewCard(url = null)).apply {
                    openPortResult = CommandResult.Ok(busy)
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(listOf(5173), repository.openedPorts)
            assertEquals(ClosePreviewPrompt(5173, busy.previews[2]), viewModel.state.value.closePrompt)
        }

    @Test
    fun a_close_that_fails_says_why_and_opens_nothing() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen()).apply {
                    openPortResult = CommandResult.Ok(busy)
                    closeResult = CommandResult.Offline
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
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
                FakeSessionRepository(testScreen().withPreviewCard()).apply {
                    openPortResults += CommandResult.Ok(busy)
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                    closeResult = CommandResult.NotFound
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.closeAndOpen()

            assertEquals(listOf(8000, 8000), repository.openedPorts)
            assertEquals(PreviewToOpen("pv-1"), viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_tapped_localhost_link_opens_through_the_port_cards_path() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.links.onTap("http://localhost:5173/")
            assertEquals(emptyList(), repository.openedPorts)
            viewModel.links.confirm()

            assertEquals(listOf(5173), repository.openedPorts)
        }

    @Test
    fun a_tapped_localhost_link_opens_its_preview_at_the_links_path() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen().withPreviewCard()).apply {
                    openPortResult = CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.links.onTap("http://localhost:5173/settings?tab=2")
            viewModel.links.confirm()

            assertEquals(PreviewToOpen("pv-1", "/settings?tab=2"), viewModel.state.value.previewToOpen)
        }

    @Test
    fun an_address_on_a_port_the_session_listens_on_opens_there_and_closes_the_sheet() =
        runTest(dispatcher) {
            val ports = listOf(OpenPort(5173, preview.label))
            val repository =
                FakeSessionRepository(testScreen().copy(openPorts = ports).withPreviewCard()).apply {
                    openPortResult = CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.showPreviews()
            viewModel.editAddress("localhost:5173/settings")
            viewModel.goToAddress()

            assertEquals(listOf(5173), repository.openedPorts)
            assertEquals(PreviewToOpen("pv-1", "/settings"), viewModel.state.value.previewToOpen)
            assertEquals(null, viewModel.state.value.previews)
        }

    @Test
    fun an_address_on_a_port_the_session_does_not_list_asks_nothing_and_says_so_until_you_type() =
        runTest(dispatcher) {
            val ports = listOf(OpenPort(5173, preview.label))
            val repository = FakeSessionRepository(testScreen().copy(openPorts = ports))
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.showPreviews()
            viewModel.editAddress("3000/settings")
            viewModel.goToAddress()

            assertEquals(emptyList(), repository.openedPorts)
            assertEquals(
                PreviewsSheetState("3000/settings", AddressProblem.NotListening(3000)),
                viewModel.state.value.previews,
            )

            viewModel.editAddress("3000/setting")
            assertEquals(PreviewsSheetState("3000/setting"), viewModel.state.value.previews)
        }

    @Test
    fun a_refused_address_says_why_and_opens_nothing() =
        runTest(dispatcher) {
            val ports = listOf(OpenPort(5173, preview.label))
            val repository = FakeSessionRepository(testScreen().copy(openPorts = ports))
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.showPreviews()
            viewModel.editAddress("5173/__rafiq/enter")
            viewModel.goToAddress()

            assertEquals(emptyList(), repository.openedPorts)
            assertEquals(
                AddressProblem.Refused(LinkRefusal.PREVIEW_PATH),
                viewModel.state.value.previews
                    ?.problem,
            )
            assertEquals(null, viewModel.links.prompt.value)
        }

    @Test
    fun a_public_address_opens_as_a_tapped_link_would_and_closes_the_sheet() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.showPreviews()
            viewModel.editAddress("example.com/docs")
            viewModel.goToAddress()

            assertEquals(null, viewModel.state.value.previews)
            assertEquals(
                LinkPrompt.Confirm("https://example.com/docs", LinkTarget.PublicPage("https://example.com/docs")),
                viewModel.links.prompt.value,
            )
            assertEquals(emptyList(), repository.openedPorts)
        }

    @Test
    fun a_path_waits_through_closing_a_preview_to_free_a_slot() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(testScreen().withPreviewCard()).apply {
                    openPortResults += CommandResult.Ok(busy)
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000, "/docs")
            viewModel.closeAndOpen()

            assertEquals(PreviewToOpen("pv-1", "/docs"), viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_tapped_link_to_your_server_reaches_nothing() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel =
                SessionViewModel(repository, "s-1", bridgeHost = "studio.example.com", listDispatcher = dispatcher)

            viewModel.links.onTap("http://studio.example.com:5173/")
            viewModel.links.confirm()

            assertEquals(emptyList(), repository.openedPorts)
        }

    @Test
    fun a_port_the_session_no_longer_has_says_so_and_opens_nothing() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)

            assertEquals(PortGoneFeedback, viewModel.state.value.feedback)
            assertEquals(null, viewModel.state.value.previewToOpen)
        }

    @Test
    fun a_gone_session_and_an_old_bridge_say_what_they_are_not_that_the_port_went_away() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen())
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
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
                FakeSessionRepository(testScreen()).apply {
                    openPortResults += CommandResult.Ok(busy)
                    openPortResults += CommandResult.Ok(PortOpen.Opened(preview))
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            assertEquals(ClosePreviewPrompt(5173, busy.previews[2]), viewModel.state.value.closePrompt)
            assertEquals(emptyList(), repository.closedPreviews, "nothing closes before you answer")

            viewModel.closeAndOpen()
            repository.screen.update { it.withPreviewCard() }

            assertEquals(listOf("pv-old-a"), repository.closedPreviews)
            assertEquals(listOf(5173, 5173), repository.openedPorts)
            assertEquals(null, viewModel.state.value.closePrompt)
            assertEquals(PreviewToOpen("pv-1"), viewModel.state.value.previewToOpen)
        }

    @Test
    fun no_on_the_close_prompt_closes_nothing_and_opens_nothing() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(testScreen()).apply { openPortResult = CommandResult.Ok(busy) }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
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
            val repository = FakeSessionRepository(testScreen()).apply { openPortResult = CommandResult.Ok(busy) }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(8000)
            viewModel.closeAndOpen()

            assertEquals(listOf("pv-old-a"), repository.closedPreviews)
            assertEquals(listOf(8000, 8000), repository.openedPorts)
            assertEquals(null, viewModel.state.value.closePrompt)
            assertEquals(SlotsBusyFeedback, viewModel.state.value.feedback)
        }

    @Test
    fun nothing_that_carries_a_preview_path_prints_it() {
        val held =
            listOf(
                PreviewToOpen("pv-1", "/admin?token=secret-token"),
                ClosePreviewPrompt(5173, busy.previews[0], "/admin?token=secret-token"),
            )
        for (value in held) {
            val text = value.toString()
            assertFalse("secret-token" in text || "admin" in text, text)
        }
    }

    @Test
    fun a_second_open_while_one_is_on_its_way_leaves_the_sheet_alone() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<CommandResult<PortOpen>>()
            val ports = listOf(OpenPort(5173, preview.label))
            val repository = FakeSessionRepository(testScreen().copy(openPorts = ports)).apply { openPortGates += gate }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.openPort(5173)
            viewModel.showPreviews()
            viewModel.openPort(5173)

            // The tap was dropped, so the sheet it came from stays where you left it.
            assertEquals(PreviewsSheetState(), viewModel.state.value.previews)
            assertEquals(listOf(5173), repository.openedPorts)
        }
}
