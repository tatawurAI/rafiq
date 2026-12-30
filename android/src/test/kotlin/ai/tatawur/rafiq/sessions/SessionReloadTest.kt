package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The loading state shows once per view. The view model follows the session's flow for its whole life, so leaving
 * the screen and coming back never starts that flow over; the repository catches up on return without loading.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionReloadTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val session = Session("s-1", "claude-code", "/srv/weather-app", "weather-app", AgentState.DONE, 0, 0)
    private val chat =
        SessionScreenState(
            sessionId = "s-1",
            session = session,
            threads = listOf(ThreadTab("t-main", null, ThreadKind.MAIN, "Main", AgentState.DONE, 0)),
            lastSeq = 40,
        )

    /** A repository that gives each collection of the session the next of [loads]. */
    private fun repository(loads: ArrayDeque<Flow<SessionLoad>>): SessionRepository {
        val connection = MutableStateFlow<ConnectionState>(ConnectionState.Live)
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SessionRepository::class.java)) { _, method, _ ->
            when (method.name) {
                "openSession" -> flow<SessionLoad> { emitAll(loads.removeFirst()) }
                "getConnection" -> connection
                else -> error("Unexpected call: ${method.name}")
            }
        } as SessionRepository
    }

    @Test
    fun leaving_the_screen_for_longer_than_the_list_is_kept_does_not_start_the_session_over() =
        runTest(dispatcher) {
            val stillLoading = MutableStateFlow<SessionLoad>(SessionLoad.Loading(session))
            val ready = flow { emitAll(flowOf(SessionLoad.Loading(session), SessionLoad.Ready(chat))) }
            val loads = ArrayDeque(listOf(ready, stillLoading))
            val viewModel = SessionViewModel(repository(loads), "s-1", listDispatcher = dispatcher)

            val first = backgroundScope.launch { viewModel.state.collect {} }
            assertTrue(viewModel.state.value.isLoaded)
            viewModel.selectThread("t-main")
            assertTrue(viewModel.state.value.isLoaded, "switching threads keeps the chat")
            // The app goes to the background for longer than the view model keeps the flow running.
            first.cancel()
            advanceTimeBy(10_000)
            backgroundScope.launch { viewModel.state.collect {} }

            assertEquals(1, loads.size, "the session's flow was followed once, not started over")
            assertTrue(viewModel.state.value.isLoaded)
            assertEquals(40, viewModel.state.value.screen.lastSeq)
        }

    @Test
    fun the_spinner_shows_only_once_the_repository_says_the_load_is_slow() =
        runTest(dispatcher) {
            val load = MutableStateFlow<SessionLoad>(SessionLoad.Loading(session, showProgress = false))
            val viewModel = SessionViewModel(repository(ArrayDeque(listOf(load))), "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            assertFalse(viewModel.state.value.showProgress, "a quick load shows no spinner")
            load.value = SessionLoad.Loading(session, showProgress = true)
            assertTrue(viewModel.state.value.showProgress)
            load.value = SessionLoad.Ready(chat)
            assertFalse(viewModel.state.value.showProgress)
        }

    @Test
    fun another_server_shows_loading_and_forgets_the_chat_of_the_one_before() =
        runTest(dispatcher) {
            val load = MutableStateFlow<SessionLoad>(SessionLoad.Ready(chat))
            val viewModel = SessionViewModel(repository(ArrayDeque(listOf(load))), "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            assertEquals(chat, viewModel.newestState)

            // The repository sends loading again only for another server, or none.
            load.value = SessionLoad.Loading(session)

            assertFalse(viewModel.state.value.isLoaded)
            assertEquals(null, viewModel.newestState, "the earlier-window guards compare with nothing")
        }

    @Test
    fun a_view_that_never_drew_the_chat_shows_loading() =
        runTest(dispatcher) {
            val loads = ArrayDeque<Flow<SessionLoad>>(listOf(MutableStateFlow(SessionLoad.Loading(session))))
            val viewModel = SessionViewModel(repository(loads), "s-1", listDispatcher = dispatcher)

            backgroundScope.launch { viewModel.state.collect {} }

            assertFalse(viewModel.state.value.isLoaded)
            assertEquals(
                "weather-app",
                viewModel.state.value.screen.session
                    ?.title,
                "the header names the session",
            )
        }
}
