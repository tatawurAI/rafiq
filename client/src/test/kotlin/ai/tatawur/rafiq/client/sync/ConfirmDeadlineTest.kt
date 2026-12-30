package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A confirm your server is slow to answer (ADR 0025): after the deadline the cached chat shows, marked as catching
 * up, and the answer then moves it once to where your server is, with nothing lost or applied twice.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class ConfirmDeadlineTest {
    private val log = FastOpenTest.turns(SESSION, count = 20)
    private val cachedUpTo = 42L

    @Test
    fun a_confirm_that_hangs_shows_the_cached_chat_at_the_deadline_and_the_answer_moves_it_once() =
        runTest {
            val bridge = BacklogBridge(log, SESSION).apply { gate = CompletableDeferred() }
            val store = cached(cachedUpTo)
            val repository = repository(bridge, store)
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }

            advanceTimeBy(DEADLINE_MS - 1)
            runCurrent()
            assertEquals(listOf("Loading", "Loading+spinner"), seen.map { it.describe() })

            advanceTimeBy(1)
            runCurrent()
            assertEquals("Ready($cachedUpTo, catching up)", seen.last().describe())
            assertEquals(DEADLINE_MS, testScheduler.currentTime)

            checkNotNull(bridge.gate).complete(Unit)
            runCurrent()

            assertEquals(
                listOf("Loading", "Loading+spinner", "Ready($cachedUpTo, catching up)", "Ready(${log.last().seq})"),
                seen.map { it.describe() },
            )
            assertEquals(SessionReducer.fold(SESSION, log), assertIs<SessionLoad.Ready>(seen.last()).state)
            assertEquals(log, store.events(SESSION), "every event cached once, in order")
        }

    @Test
    fun a_confirm_that_answers_in_time_never_shows_a_chat_as_catching_up() =
        runTest {
            val repository = repository(BacklogBridge(log, SESSION), cached(cachedUpTo))
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }

            advanceTimeBy(10 * DEADLINE_MS)

            assertEquals(listOf("Loading", "Ready(${log.last().seq})"), seen.map { it.describe() })
        }

    @Test
    fun with_nothing_cached_the_deadline_shows_no_chat() =
        runTest {
            val bridge = BacklogBridge(log, SESSION).apply { gate = CompletableDeferred() }
            val repository = repository(bridge, InMemoryEventStore())
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }

            advanceTimeBy(5 * DEADLINE_MS)

            assertEquals(listOf("Loading", "Loading+spinner"), seen.map { it.describe() })
        }

    @Test
    fun a_slow_catch_up_after_the_background_never_marks_the_chat_as_catching_up() =
        runTest {
            val bridge = BacklogBridge(log, SESSION)
            val conditions = FakeConditions()
            val repository = repository(bridge, cached(cachedUpTo), conditions)
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }
            runCurrent()
            conditions.visible.value = false
            runCurrent()

            // The open's deadline has not run out yet: it must not mark the chat held again on return.
            bridge.gate = CompletableDeferred()
            conditions.visible.value = true
            advanceTimeBy(5 * DEADLINE_MS)
            checkNotNull(bridge.gate).complete(Unit)
            runCurrent()

            assertTrue(seen.none { it is SessionLoad.Ready && it.catchingUp }, seen.map { it.describe() }.toString())
            assertEquals("Ready(${log.last().seq})", seen.last().describe())
        }

    @Test
    fun events_on_the_socket_while_catching_up_land_once_with_the_answer() =
        runTest {
            // The confirm hangs, then fails, so the socket brings the rest while the chat is still held.
            val bridge = BacklogBridge(log, SESSION).apply { gate = CompletableDeferred() }
            val store = cached(cachedUpTo)
            val repository = repository(bridge, store, source = ReplayingSource(log))
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }

            advanceTimeBy(DEADLINE_MS)
            runCurrent()
            assertEquals("Ready($cachedUpTo, catching up)", seen.last().describe())

            checkNotNull(bridge.gate).completeExceptionally(IOException("reset"))
            advanceTimeBy(5 * DEADLINE_MS)

            val ready = seen.filterIsInstance<SessionLoad.Ready>()
            assertEquals(SessionReducer.fold(SESSION, log), ready.last().state, "exactly where your server is")
            assertEquals(1, ready.count { it.catchingUp }, "caught up once")
            assertTrue(!ready.last().catchingUp)
            assertEquals(log, store.events(SESSION), "every event cached once, in order")
        }

    @Test
    fun a_server_out_of_reach_ends_catching_up_and_shows_the_cached_chat() =
        runTest {
            val bridge = BacklogBridge(log, SESSION).apply { gate = CompletableDeferred() }
            val repository = repository(bridge, cached(cachedUpTo), source = DownSource())
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }

            advanceTimeBy(DEADLINE_MS)
            runCurrent()
            assertEquals("Ready($cachedUpTo, catching up)", seen.last().describe())

            // The request fails as out of reach, and so does the socket after it.
            checkNotNull(bridge.gate).completeExceptionally(IOException("unreachable"))
            runCurrent()

            assertEquals("Ready($cachedUpTo)", seen.last().describe(), "the lock clears with the cached chat")
        }

    private suspend fun cached(upTo: Long) =
        InMemoryEventStore().apply { log.filter { it.seq <= upTo }.forEach { append(it) } }

    private fun TestScope.repository(
        http: HttpTransport,
        store: EventStore,
        conditions: FakeConditions = FakeConditions(),
        source: EventSource = IdleSource(),
    ) = SyncingSessionRepository(
        http = http,
        source = source,
        store = store,
        conditions = conditions,
        credentials = pairedWith(),
        scope = backgroundScope,
        work = StandardTestDispatcher(testScheduler),
        nowMs = { testScheduler.currentTime },
        random = Random(seed = 1),
    )

    /** A socket your server never answers on. */
    private class DownSource : EventSource {
        override fun open(
            url: String,
            token: String,
        ) = flow<SocketFrame> { throw IOException("unreachable") }
    }

    private fun SessionLoad.describe(): String =
        when (this) {
            is SessionLoad.Loading -> if (showProgress) "Loading+spinner" else "Loading"
            is SessionLoad.Ready -> "Ready(${state.lastSeq}${if (catchingUp) ", catching up" else ""})"
        }

    private companion object {
        const val SESSION = "ses_weather"

        // Mirrors SyncingSessionRepository.CONFIRM_DEADLINE, which is private: a change there fails these tests.
        const val DEADLINE_MS = 1_500L
    }
}
