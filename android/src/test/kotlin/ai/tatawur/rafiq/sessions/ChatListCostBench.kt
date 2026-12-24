package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.assertEquals

/**
 * What one streamed token costs from the event to the rows the chat draws, in one conversation of 5,000 and of 50,000
 * events (issue 169). It reports the times and asserts none, so it decides whether the list has to be built
 * incrementally. Its fold takes a few seconds, so it runs only when asked:
 *
 * `RAFIQ_BENCH=1 timeout 900 ./gradlew :android:testDebugUnitTest --tests '*ChatListCostBench*' --rerun`
 *
 * The times are in the test's standard output, in `android/build/test-results/testDebugUnitTest/`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@EnabledIfEnvironmentVariable(named = "RAFIQ_BENCH", matches = "1")
class ChatListCostBench {
    private val main = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun one_streamed_token_through_to_the_rows() =
        runTest(main) {
            for (size in listOf(SMALL, LARGE)) {
                var state = SessionReducer.fold(SESSION_ID, LongChat.events(size))
                val repository = FakeSessionRepository(state)
                // The list dispatcher is the test's own, so each update is built before the clock stops.
                val viewModel = SessionViewModel(repository, SESSION_ID, listDispatcher = main)
                val collecting = launch { viewModel.state.collect {} }
                val reduceNs = mutableListOf<Long>()
                val totalNs = mutableListOf<Long>()
                repeat(WARM_UP + MEASURED) { round ->
                    val event = LongChat.token(state)
                    val start = System.nanoTime()
                    state = SessionReducer.reduce(state, event).state
                    val reduced = System.nanoTime()
                    repository.screen.value = state
                    val rows = viewModel.state.value.rows
                    val end = System.nanoTime()
                    assertEquals(STREAMING, rows.last().key)
                    if (round >= WARM_UP) {
                        reduceNs += reduced - start
                        totalNs += end - start
                    }
                }
                collecting.cancel()
                println(
                    "chat list, $size events, ${viewModel.state.value.rows.size} rows: one token takes " +
                        "${median(totalNs)} ms from event to rows (median of $MEASURED), of which the reducer " +
                        "${median(reduceNs)} ms",
                )
            }
        }

    private fun median(nanos: List<Long>): String = "%.3f".format(nanos.sorted()[nanos.size / 2] / NANOS_PER_MS)

    private companion object {
        const val SESSION_ID = LongChat.SESSION_ID
        const val STREAMING = LongChat.STREAMING
        const val SMALL = 5_000
        const val LARGE = 50_000
        const val WARM_UP = 100
        const val MEASURED = 200
        const val NANOS_PER_MS = 1_000_000.0
    }
}
