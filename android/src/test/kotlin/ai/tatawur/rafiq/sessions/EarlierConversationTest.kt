package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.EARLIER_PAGE_BYTES
import ai.tatawur.rafiq.client.EARLIER_WINDOW_BYTES
import ai.tatawur.rafiq.client.EarlierFold
import ai.tatawur.rafiq.client.EarlierPage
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
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun load_older_moves_the_window_and_shows_it_is_reading_until_then() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageItems = listOf(message("older", 2), message("old", 3))
                    pageAnswer = CompletableDeferred()
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            assertTrue(row(viewModel).hasOlder)

            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
            assertTrue(row(viewModel).loading)
            repository.pageAnswer?.complete(Unit)

            assertEquals(listOf("earlier:t-main", "older", "old", "new"), keys(viewModel))
            assertFalse(row(viewModel).loading)
            assertFalse(row(viewModel).hasOlder)
        }

    @Test
    fun the_list_starts_afresh_when_the_window_changes_and_not_while_the_chat_streams() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageWindow = { kept ->
                        kept.copy(
                            timelines =
                                mapOf("t-main" to listOf(message("older", 2)) + kept.timelines.getValue("t-main")),
                            fromSeq = 2,
                            hasOlder = false,
                        )
                    }
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            assertNull(viewModel.state.value.earlierWindow)

            viewModel.toggleEarlierConversation("t-main")
            val opened = viewModel.state.value.earlierWindow
            assertNotNull(opened)
            repository.screen.update {
                it.copy(timelines = mapOf("t-main" to listOf(message("new", 6), message("next", 7))), lastSeq = 7)
            }
            assertEquals(listOf("earlier:t-main", "old", "new", "next"), keys(viewModel))
            assertEquals(opened, viewModel.state.value.earlierWindow, "a streamed message keeps the list")

            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
            val older = viewModel.state.value.earlierWindow
            assertEquals(listOf("earlier:t-main", "older", "old", "new", "next"), keys(viewModel))
            assertNotNull(older)
            assertNotEquals(opened, older)

            viewModel.toggleEarlierConversation("t-main")
            assertNull(viewModel.state.value.earlierWindow)
        }

    @Test
    fun a_page_read_that_comes_back_after_the_row_folded_is_dropped() =
        runTest(dispatcher) {
            val pending = CompletableDeferred<Unit>()
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageItems = listOf(message("older", 2))
                    pageAnswer = pending
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)

            // Folded and opened again: a fresh first page, and the page read for the old window is stale.
            viewModel.toggleEarlierConversation("t-main")
            viewModel.toggleEarlierConversation("t-main")
            pending.complete(Unit)

            assertEquals(1, repository.pageReadsStopped)
            assertEquals(listOf("earlier:t-main", "old", "new"), keys(viewModel))
            assertFalse(row(viewModel).loading)
        }

    @Test
    fun a_page_read_still_on_its_way_stops_when_a_newer_conversation_starts() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageAnswer = CompletableDeferred()
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)

            repository.newConversation()

            assertEquals(1, repository.pageReadsStopped)
            assertEquals(0, viewModel.earlierHeld)
        }

    @Test
    fun the_window_lets_go_of_its_far_end_when_you_tap_so_it_is_not_held_beside_the_page() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    // As much as a full window holds.
                    earlierItems = bigMessages(100, WINDOW_ITEMS)
                    earlierHasOlder = true
                    pageAnswer = CompletableDeferred()
                    // A full page in front of what the window kept.
                    pageWindow = { kept ->
                        kept.copy(
                            timelines =
                                mapOf(
                                    "t-main" to
                                        bigMessages(100 - PAGE_ITEMS, PAGE_ITEMS) + kept.timelines.getValue("t-main"),
                                ),
                        )
                    }
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            val opened = viewModel.earlierHeldBytes
            val openedWindow = viewModel.state.value.earlierWindow

            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
            val whileReading = viewModel.earlierHeldBytes
            // The list lets go of the far end too, not only the view model.
            assertNotEquals(openedWindow, viewModel.state.value.earlierWindow)
            repository.pageAnswer?.complete(Unit)

            assertTrue(opened > WINDOW_BYTES - PAGE_BYTES)
            assertTrue(whileReading <= WINDOW_BYTES - PAGE_BYTES, "held $whileReading bytes while the page was read")
            assertTrue(row(viewModel).loading.not())
            assertTrue(viewModel.earlierHeldBytes <= WINDOW_BYTES, "held ${viewModel.earlierHeldBytes} bytes after it")
        }

    @Test
    fun a_page_read_for_the_smaller_window_is_dropped_after_the_row_folds_and_opens_again() =
        runTest(dispatcher) {
            val pending = CompletableDeferred<Unit>()
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = bigMessages(100, WINDOW_ITEMS)
                    earlierHasOlder = true
                    pageItems = listOf(message("older", 2))
                    pageAnswer = pending
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
            val smaller = viewModel.earlierHeldBytes

            viewModel.toggleEarlierConversation("t-main")
            viewModel.toggleEarlierConversation("t-main")
            pending.complete(Unit)

            assertEquals(1, repository.pageReadsStopped)
            assertTrue(
                viewModel.state.value.timeline
                    .none { it.key == "older" },
            )
            assertTrue(viewModel.earlierHeldBytes > smaller, "the row shows a fresh first read, not the smaller window")
            assertFalse(row(viewModel).loading)
        }

    @Test
    fun load_newer_brings_the_item_above_it_into_view_once_the_page_lands() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old-1", 2), message("old-2", 3))
                    earlierUntilSeq = 4
                    pageAnswer = CompletableDeferred()
                    pageWindow = { kept ->
                        kept.copy(
                            timelines = mapOf("t-main" to kept.timelines.getValue("t-main") + message("old-3", 4)),
                            untilSeq = 5,
                        )
                    }
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            assertTrue(
                viewModel.state.value.timeline
                    .any { it is TimelineItem.EarlierNewer },
            )

            viewModel.loadEarlierPage("t-main", EarlierPage.NEWER)
            assertEquals(null, viewModel.state.value.scrollToKey, "nothing moves before the page lands")
            val before = viewModel.state.value.earlierWindow
            repository.pageAnswer?.complete(Unit)
            assertNotEquals(before, viewModel.state.value.earlierWindow)

            assertEquals("old-2", viewModel.state.value.scrollToKey)
            assertEquals(listOf("earlier:t-main", "old-1", "old-2", "old-3", "new"), keys(viewModel))
        }

    @Test
    fun a_page_read_that_fails_keeps_the_button_and_says_so() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageWindow = { it.copy(failed = EarlierPage.OLDER) }
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")

            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)

            assertTrue(row(viewModel).failed)
            assertTrue(row(viewModel).hasOlder)
            assertFalse(row(viewModel).loading)
            assertEquals(listOf("earlier:t-main", "old", "new"), keys(viewModel))
        }

    @Test
    fun a_retry_after_a_failed_page_read_shows_the_spinner_without_the_failure() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageWindow = { it.copy(failed = EarlierPage.OLDER) }
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
            assertTrue(row(viewModel).failed)

            repository.pageAnswer = CompletableDeferred()
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)

            assertTrue(row(viewModel).loading)
            assertFalse(row(viewModel).failed)
        }

    @Test
    fun a_page_read_starting_builds_the_chat_list_again_so_the_row_shows_its_spinner() =
        runTest(dispatcher) {
            val repository =
                FakeSessionRepository(screen).apply {
                    earlierItems = listOf(message("old", 3))
                    earlierHasOlder = true
                    pageAnswer = CompletableDeferred()
                }
            val viewModel = SessionViewModel(repository, "s-1", listDispatcher = dispatcher)
            backgroundScope.launch { viewModel.state.collect {} }
            viewModel.toggleEarlierConversation("t-main")
            val before = viewModel.state.value.rows

            // The window has room, so the read keeps the very same window: only the page being read changes.
            viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)

            assertTrue(viewModel.state.value.rows !== before)
            val row =
                (
                    viewModel.state.value.rows
                        .first() as TimelineRow.Single
                ).item as TimelineItem.EarlierConversation
            assertTrue(row.loading)
        }

    @Test
    fun load_older_tapped_while_the_list_for_a_newer_conversation_is_built_reads_nothing() =
        runTest(dispatcher) {
            var listThread: Thread? = null
            val list = Executors.newSingleThreadExecutor { task -> Thread(task).also { listThread = it } }
            try {
                val building = CountDownLatch(1)
                val release = CountDownLatch(1)
                val repository =
                    FakeSessionRepository(screen).apply {
                        earlierItems = listOf(message("old", 3))
                        earlierHasOlder = true
                    }
                val viewModel = SessionViewModel(repository, "s-1", listDispatcher = list.asCoroutineDispatcher())
                backgroundScope.launch { viewModel.state.collect {} }
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) { viewModel.state.first { it.screen.conversationStarts["t-main"] == 5L } }
                }
                viewModel.toggleEarlierConversation("t-main")
                yield()
                assertEquals(1, viewModel.earlierHeld)

                // A newer conversation starts. The list thread takes it as the newest state, then is held where it
                // would let go of the stale window.
                val starts = HeldOnThread(mapOf("t-main" to 7L), { listThread }, building, release)
                repository.screen.update { it.copy(conversationStarts = starts, lastSeq = 7) }
                assertTrue(building.await(5, TimeUnit.SECONDS))

                // You tap "Load older" on the window you still see.
                viewModel.loadEarlierPage("t-main", EarlierPage.OLDER)
                yield()
                val readsStarted = repository.pageReadsStarted
                val held = viewModel.earlierHeld
                release.countDown()

                assertEquals(0, readsStarted)
                assertEquals(0, held)
            } finally {
                list.shutdownNow()
            }
        }

    /** [starts], whose first lookup on [thread] waits for [release], after saying so with [building]. */
    private class HeldOnThread(
        private val starts: Map<String, Long>,
        private val thread: () -> Thread?,
        private val building: CountDownLatch,
        private val release: CountDownLatch,
    ) : AbstractMap<String, Long>() {
        override val entries: Set<Map.Entry<String, Long>> get() = starts.entries

        override fun get(key: String): Long? {
            if (Thread.currentThread() === thread() && building.count > 0) {
                building.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return starts[key]
        }
    }

    private fun bigMessages(
        from: Int,
        count: Int,
    ) = (from until from + count).map {
        TimelineItem.Message("m$it", it.toLong(), MessageRole.AGENT, listOf(ContentBlock.Markdown(BIG)), false)
    }

    private fun row(viewModel: SessionViewModel) =
        viewModel.state.value.timeline
            .first() as TimelineItem.EarlierConversation

    private fun keys(viewModel: SessionViewModel) =
        viewModel.state.value.timeline
            .map { it.key }

    private companion object {
        // A message of this many characters is about 1 MB by the estimate of ADR 0022.
        const val MEGA_CHARS = 500_000
        val BIG = "x".repeat(MEGA_CHARS)

        // The budgets of ADR 0023: a page, and the whole window of the open row.
        const val PAGE_BYTES = EARLIER_PAGE_BYTES
        const val WINDOW_BYTES = EARLIER_WINDOW_BYTES

        // What one of these messages comes to by the estimate: a cost per item and two bytes a character.
        const val BIG_BYTES = 1_000L + 2L * MEGA_CHARS
        const val PAGE_ITEMS = (PAGE_BYTES / BIG_BYTES).toInt()
        const val WINDOW_ITEMS = (WINDOW_BYTES / BIG_BYTES).toInt()
    }
}
