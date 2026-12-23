package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.EarlierFold
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The view holds an earlier conversation it read only while its row is open at the current start (ADR 0023). */
@OptIn(ExperimentalCoroutinesApi::class)
class EarlierConversationTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun message(
        key: String,
        seq: Long,
    ) = TimelineItem.Message(key, seq, MessageRole.AGENT, listOf(ContentBlock.Markdown(key)), isStreaming = false)

    // One earlier conversation, of one message, ended at seq 5.
    private val screen =
        testScreen().copy(
            timelines = mapOf("t-main" to listOf(message("new", 6))),
            conversationStarts = mapOf("t-main" to 5),
            earlier = mapOf("t-main" to EarlierFold(items = 1, messages = 1, firstSeq = 2, starts = listOf(5))),
            lastSeq = 6,
        )

    // A newer conversation started on the main thread at seq 7.
    private fun FakeSessionRepository.newConversation(earlierThreads: Map<String, String> = emptyMap()) =
        this.screen.update { state ->
            state.copy(
                earlierThreads = earlierThreads,
                conversationStarts = mapOf("t-main" to 7),
                earlier = mapOf("t-main" to EarlierFold(items = 2, messages = 2, firstSeq = 2, starts = listOf(5, 7))),
                lastSeq = 7,
            )
        }

    @Test
    fun an_opened_row_shows_what_was_read_and_a_newer_conversation_lets_it_go() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(screen).apply { earlierItems = listOf(message("old", 2)) }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }

            viewModel.toggleEarlierConversation("t-main")
            assertEquals(
                listOf("earlier:t-main", "old", "new"),
                viewModel.state.value.timeline
                    .map { it.key },
            )
            assertEquals(1, viewModel.earlierHeld)

            repository.newConversation()

            assertEquals(0, viewModel.earlierHeld)
            // The row folds again, and the message of seq 6 now belongs to an earlier conversation too.
            assertEquals(
                listOf("earlier:t-main"),
                viewModel.state.value.timeline
                    .map { it.key },
            )
        }

    @Test
    fun a_read_still_on_its_way_stops_when_a_newer_conversation_starts() =
        runTest(dispatcher) {
            val repository = FakeSessionRepository(screen).apply { earlierAnswer = CompletableDeferred() }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            val row =
                viewModel.state.value.timeline
                    .first() as TimelineItem.EarlierConversation
            assertTrue(row.loading)

            repository.newConversation()

            assertEquals(1, repository.earlierReadsStopped)
            assertEquals(0, viewModel.earlierHeld)
        }

    @Test
    fun a_row_opened_while_the_list_for_a_newer_conversation_is_built_reads_nothing() =
        runTest(dispatcher) {
            val listThread = Executors.newSingleThreadExecutor()
            try {
                val building = CountDownLatch(1)
                val release = CountDownLatch(1)
                val repository = FakeSessionRepository(screen).apply { earlierItems = listOf(message("old", 2)) }
                val viewModel =
                    SessionViewModel(repository, "s-1", listDispatcher = listThread.asCoroutineDispatcher())
                backgroundScope.launch { viewModel.state.collect {} }
                // The list is built on a real thread, so this waits in real time.
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { viewModel.state.first { it.screen.conversationStarts["t-main"] == 5L } }
                }

                // A newer conversation starts, and building its chat list takes a while: the list reads which
                // thread each subagent belongs to, and the test holds it there.
                repository.newConversation(earlierThreads = HeldMap(building, release))
                assertTrue(building.await(5, TimeUnit.SECONDS))

                // You tap the row on the screen you still see, from before the newer conversation started.
                viewModel.toggleEarlierConversation("t-main")
                // A read that started would run now, while the list is still held.
                yield()
                val readsStarted = repository.earlierReadsStarted
                val held = viewModel.earlierHeld
                release.countDown()

                assertEquals(0, readsStarted)
                assertEquals(0, held)
            } finally {
                listThread.shutdownNow()
            }
        }

    /** An empty map whose lookups wait for [release], after saying so with [building]. */
    private class HeldMap(
        private val building: CountDownLatch,
        private val release: CountDownLatch,
    ) : AbstractMap<String, String>() {
        override val entries: Set<Map.Entry<String, String>> = emptySet()

        override fun get(key: String): String? {
            building.countDown()
            release.await(5, TimeUnit.SECONDS)
            return null
        }
    }
}
