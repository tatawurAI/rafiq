package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionReducer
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
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One streamed token, from the event to the rows the chat draws, does no work over the whole conversation beyond
 * grouping its rows (issue #169). A de-duplication pass, a split of every item, or a set of every message you sent
 * would each cost as much again, and so would comparing two versions of the chat from their first item. It counts
 * bytes allocated rather than time, so it does not depend on the machine.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatListCostTest {
    private val main = UnconfinedTestDispatcher()
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun a_streamed_token_costs_no_more_than_grouping_the_rows() =
        runTest(main) {
            var state = SessionReducer.fold(LongChat.SESSION_ID, LongChat.events(EVENTS))
            val repository = FakeSessionRepository(state)
            // The list dispatcher is the test's own, so each update is built on this thread, where it is counted.
            val viewModel = SessionViewModel(repository, LongChat.SESSION_ID, listDispatcher = main)
            val collecting = launch { viewModel.state.collect {} }
            // A prompt the agent does not have yet, so each update also looks for your message.
            viewModel.updateDraft("Run the tests")
            viewModel.send()
            assertEquals(1, viewModel.state.value.echoes.size)

            // Each round also groups the same chat on its own, so both medians come from the same runs.
            val rounds =
                List(WARM_UP + MEASURED) {
                    val before = threads.currentThreadAllocatedBytes
                    state = SessionReducer.reduce(state, LongChat.token(state)).state
                    repository.screen.value = state
                    assertEquals(
                        LongChat.STREAMING,
                        viewModel.state.value.rows
                            .last()
                            .key,
                    )
                    val token = threads.currentThreadAllocatedBytes - before
                    val beforeGrouping = threads.currentThreadAllocatedBytes
                    groupSteps(viewModel.state.value.timeline)
                    token to threads.currentThreadAllocatedBytes - beforeGrouping
                }.drop(WARM_UP)
            val perToken = rounds.map { it.first }.sorted()[MEASURED / 2]
            val grouping = rounds.map { it.second }.sorted()[MEASURED / 2]
            val chat = viewModel.state.value.timeline
            collecting.cancel()

            assertTrue(
                perToken < grouping + MOST_OTHER_BYTES,
                "a token allocated $perToken bytes, of which grouping ${chat.size} items takes $grouping",
            )
        }

    private companion object {
        const val EVENTS = 20_000
        const val WARM_UP = 20
        const val MEASURED = 41

        // Everything but the grouping allocates about 6 KB. A set of the 2,000 messages you sent is over 100 KB,
        // and a copy of the 12,000 items' list about 50 KB.
        const val MOST_OTHER_BYTES = 32_000L
    }
}
