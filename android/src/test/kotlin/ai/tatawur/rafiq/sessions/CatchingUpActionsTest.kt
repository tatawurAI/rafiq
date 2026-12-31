package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.protocol.OpenPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A chat shown from the cache before your server confirmed it may be behind (ADR 0025): nothing you do in it reaches
 * your server until it has caught up, and then everything does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CatchingUpActionsTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val approval = ApprovalCard("ap-1", "s-1", "t-main", "c-1", "Run it?", emptyList(), expiresAtMs = null)
    private val screen = testScreen(approvals = listOf(approval)).copy(openPorts = listOf(OpenPort(5173, "node")))

    @Test
    fun approvals_and_ports_wait_while_the_chat_catches_up_and_work_once_it_has() =
        runTest(dispatcher) {
            val load = MutableStateFlow<SessionLoad>(SessionLoad.Ready(screen, catchingUp = true))
            val repository = FakeSessionRepository(screen).apply { loads = load }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            assertTrue(viewModel.state.value.isLoaded, "the cached chat shows")
            assertTrue(viewModel.state.value.catchingUp)
            viewModel.approve("ap-1", "allow")
            viewModel.openPort(5173)
            assertEquals(emptyList(), repository.answered, "no answer to a stale approval")
            assertEquals(emptyList(), repository.openedPorts, "no preview of a port that may be gone")
            assertEquals(emptySet(), viewModel.state.value.answering, "nothing shows as sending")

            load.value = SessionLoad.Ready(screen)

            assertFalse(viewModel.state.value.catchingUp)
            viewModel.approve("ap-1", "allow")
            viewModel.openPort(5173)
            assertEquals(listOf("ap-1"), repository.answered)
            assertEquals(listOf(5173), repository.openedPorts)
        }

    @Test
    fun a_sign_in_link_waits_while_the_chat_catches_up_and_says_so() =
        runTest(dispatcher) {
            val load = MutableStateFlow<SessionLoad>(SessionLoad.Ready(screen, catchingUp = true))
            val repository = FakeSessionRepository(screen).apply { loads = load }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.links.onTap(SIGN_IN_URL)
            viewModel.links.confirm()

            assertIs<LinkPrompt.CatchingUp>(viewModel.links.prompt.value)
            assertEquals(emptyList(), repository.signIns, "nothing asked of your server")

            load.value = SessionLoad.Ready(screen)
            viewModel.links.onTap(SIGN_IN_URL)
            viewModel.links.confirm()
            assertEquals(listOf(SIGN_IN_URL), repository.signIns)
        }

    @Test
    fun the_previews_address_bar_waits_while_the_chat_catches_up() =
        runTest(dispatcher) {
            val load = MutableStateFlow<SessionLoad>(SessionLoad.Ready(screen, catchingUp = true))
            val repository = FakeSessionRepository(screen).apply { loads = load }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.showPreviews()

            viewModel.editAddress(SIGN_IN_URL)
            viewModel.goToAddress()
            viewModel.editAddress("localhost:5173")
            viewModel.goToAddress()

            assertEquals(null, viewModel.links.prompt.value, "no sign-in prompt")
            assertEquals(emptyList(), repository.openedPorts, "no preview asked for")
            assertTrue(viewModel.state.value.previews != null, "the sheet stays, with Go off")
        }

    private companion object {
        const val SIGN_IN_URL = "https://login.example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A49152%2Fcb"
    }
}
