package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.sync.BacklogBridge
import ai.tatawur.rafiq.client.sync.FakeConditions
import ai.tatawur.rafiq.client.sync.InMemoryEventStore
import ai.tatawur.rafiq.client.sync.ReplayingSource
import ai.tatawur.rafiq.client.sync.SyncingSessionRepository
import ai.tatawur.rafiq.client.sync.pairedWith
import ai.tatawur.rafiq.data.BridgeClients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.InterruptedIOException
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Opening a session you have cached, through the screen's state holder and the real repository, with only the
 * bridge and the disk faked. The repository's own tests stop at the flow of loads; these check that what the
 * screen shows follows from it. One test scheduler runs the main thread, the list and the repository's work, so the
 * times below are virtual and exact.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenCachedSessionTest {
    private val main = StandardTestDispatcher()
    private val log = LongChat.events(events = 40)

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun a_cached_session_draws_its_chat_once_the_bridge_confirms_it() =
        runTest(main) {
            val bridge = BacklogBridge(log, LongChat.SESSION_ID)
            val viewModel = open(bridge)

            runCurrent()

            val state = viewModel.state.value
            assertTrue(state.isLoaded)
            assertEquals(log.last().seq, state.screen.lastSeq)
            assertTrue(state.rows.any { it.listKey == "message|${LongChat.STREAMING}" }, "the chat has rows")
            // One event early, to check the cache against your server's log.
            assertEquals(listOf(log.last().seq - 1), bridge.requestedAfter)
        }

    /**
     * The bridge never answers the confirm. The cached chat draws at the deadline, marked as catching up (ADR 0025),
     * not after the phone's call limit (the `OkHttpBridge` limit) ends the request, as it did before. Once the call
     * times out and the socket has been quiet for 1.5 s, the chat counts as caught up.
     */
    @Test
    fun a_confirm_that_hangs_draws_the_cached_chat_at_the_deadline_as_catching_up() =
        runTest(main) {
            val bridge = BacklogBridge(log, LongChat.SESSION_ID).apply { gate = CompletableDeferred() }
            val viewModel = open(bridge)
            backgroundScope.launch {
                delay(CALL_LIMIT_MS)
                bridge.gate?.completeExceptionally(InterruptedIOException("timeout"))
            }

            advanceTimeBy(DEADLINE_MS - 1)
            runCurrent()
            assertFalse(viewModel.state.value.isLoaded)
            assertTrue(viewModel.state.value.showProgress, "a spinner, before the deadline")

            advanceTimeBy(1)
            runCurrent()
            val early = viewModel.state.value
            assertTrue(early.isLoaded, "the cached chat at the deadline")
            assertTrue(early.catchingUp)
            assertEquals(log.last().seq, early.screen.lastSeq)
            assertTrue(early.rows.any { it.listKey == "message|${LongChat.STREAMING}" }, "the chat has rows")

            advanceTimeBy(CALL_LIMIT_MS + QUIET_SOCKET_MS)
            runCurrent()
            assertTrue(viewModel.state.value.isLoaded)
            assertFalse(viewModel.state.value.catchingUp, "caught up once the socket has replayed")
        }

    private suspend fun TestScope.open(bridge: BacklogBridge): SessionViewModel {
        val store = InMemoryEventStore().apply { appendAll(log) }
        val work = StandardTestDispatcher(testScheduler)
        val repository =
            SyncingSessionRepository(
                http = bridge,
                source = ReplayingSource(log),
                store = store,
                conditions = FakeConditions(),
                credentials = pairedWith(),
                scope = backgroundScope,
                work = work,
                nowMs = { testScheduler.currentTime },
                random = Random(seed = 1),
            )
        val viewModel = SessionViewModel(repository, LongChat.SESSION_ID, listDispatcher = work)
        backgroundScope.launch { viewModel.state.collect {} }
        return viewModel
    }

    private companion object {
        /** The phone's call limit, read from the client that enforces it. */
        val CALL_LIMIT_MS = BridgeClients.CALL_TIMEOUT_S * 1_000

        /**
         * Mirrors `SyncingSessionRepository.QUIET_SOCKET`, which is private. This half is a real tripwire: if that
         * wait changes, this test fails until the number is updated.
         */
        const val QUIET_SOCKET_MS = 1_500L

        /** Mirrors `SyncingSessionRepository.CONFIRM_DEADLINE`, which is private, as above. */
        const val DEADLINE_MS = 1_500L
    }
}
