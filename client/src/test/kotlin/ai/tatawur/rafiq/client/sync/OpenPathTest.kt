package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a session's view sees when opening it is slow or fails on your phone: a long cached history to fold, a cache
 * that cannot be read or written, an event that cannot be applied. The view always gets a screen, the app never
 * crashes, and a failure stops instead of repeating unseen.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class OpenPathTest {
    private val log = FastOpenTest.turns(SESSION, count = 20)
    private val lastSeq = log.last().seq
    private val failures = mutableListOf<SyncFailure>()

    @Test
    fun the_loading_state_shows_before_a_long_cached_history_is_folded() =
        runTest {
            val folding = CompletableDeferred<Unit>()
            val store = SlowFold(folding).apply { log.take(30).forEach { append(it) } }
            val repository = repository(LogBridge(log), IdleSource(), store)
            pollOnce(repository)

            val seen = mutableListOf<String>()
            backgroundScope.launch {
                repository.openSession(SESSION).collect { seen += "${it.describe()}@${testScheduler.currentTime}" }
            }
            val start = testScheduler.currentTime
            advanceTimeBy(1_000)

            // The header names the session from the list while the cache is still being read.
            assertEquals(listOf("Loading(weather-app)@$start", "Loading+spinner(weather-app)@${start + 150}"), seen)

            folding.complete(Unit)
            runCurrent()

            assertEquals("Ready($lastSeq)", seen.last().substringBefore("@"))
        }

    @Test
    fun a_cache_that_fails_to_write_at_open_drops_the_session_cache_and_still_shows_the_chat() =
        runTest {
            val store = FailingWrites().apply { log.take(10).forEach { append(it) } }
            store.batchesFail = true
            val repository = repository(LogBridge(log), IdleSource(), store)

            val ready = repository.openSession(SESSION).first { it is SessionLoad.Ready }

            assertEquals("Ready(10)", ready.describe(), "the chat in memory, and the socket carries on from it")
            assertEquals(emptyList(), store.events(SESSION), "the session's cache was dropped")
            assertEquals(listOf(SyncFailure.Kind.CACHE), failures.map { it.kind })
        }

    @Test
    fun a_cache_that_fails_to_read_at_open_loads_the_history_again() =
        runTest {
            val store = FailingReads(failFirst = 1).apply { log.take(30).forEach { append(it) } }
            val repository = repository(LogBridge(log), IdleSource(), store)

            val ready = repository.openSession(SESSION).first { it is SessionLoad.Ready }

            assertEquals(SessionReducer.fold(SESSION, log), (ready as SessionLoad.Ready).state)
            assertEquals(log, store.events(SESSION))
            assertEquals(listOf(SyncFailure(SyncFailure.Kind.CACHE, SESSION, null, LOCKED)), failures)
        }

    @Test
    fun an_event_the_cache_cannot_store_for_a_while_is_applied_once_it_can() =
        runTest {
            val store = FailingWrites().apply { log.take(30).forEach { append(it) } }
            // The history at open is current. The socket then brings an event the cache cannot store five times in a
            // row, as on a disk that is full for a while.
            store.singleFailures = 5
            val repository = repository(LogBridge(log.take(30)), StreamingSource(log), store)
            val seen = mutableListOf<SessionLoad>()

            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }
            advanceTimeBy(10.minutes)

            assertEquals(lastSeq, (seen.last() as SessionLoad.Ready).state.lastSeq, "the stream kept going")
            assertEquals(log, store.events(SESSION))
            assertEquals(ConnectionState.Live, repository.connection.value)
            assertEquals(listOf(SyncFailure(SyncFailure.Kind.APPLY, SESSION, 31, DISK_FULL)), failures)
        }

    @Test
    fun an_event_that_keeps_failing_to_apply_is_reported_once_and_tried_once_a_minute() =
        runTest {
            val store = FailingWrites().apply { log.take(30).forEach { append(it) } }
            // Not a storage error, so it will most likely fail every time.
            store.singleFailures = Int.MAX_VALUE
            store.singleError = ::StoreBug
            val source = StreamingSource(log)
            val repository = repository(LogBridge(log.take(30)), source, store)

            backgroundScope.launch { repository.openSession(SESSION).collect {} }
            advanceTimeBy(10.seconds)
            assertEquals(3, source.opened, "three quick tries on the same event")
            val offline = repository.connection.value
            assertIs<ConnectionState.Offline>(offline)
            assertTrue(checkNotNull(offline.retryAtMs) > testScheduler.currentTime, "it says when it tries again")

            advanceTimeBy(50.seconds)
            assertEquals(3, source.opened)
            advanceTimeBy(5.seconds)
            assertEquals(4, source.opened, "then once a minute")
            assertEquals(listOf(SyncFailure(SyncFailure.Kind.APPLY, SESSION, 31, StoreBug::class.java.name)), failures)
        }

    @Test
    fun a_bug_in_the_cache_at_open_is_not_taken_for_a_broken_cache() =
        runTest {
            val store = FailingReads(failFirst = 1, error = ::StoreBug).apply { log.take(30).forEach { append(it) } }
            val repository = repository(LogBridge(log), IdleSource(), store)

            assertFailsWith<StoreBug> { repository.openSession(SESSION).first { it is SessionLoad.Ready } }

            assertEquals(log.take(30), store.events(SESSION), "the cached history stays")
            assertEquals(emptyList(), failures)
        }

    @Test
    fun a_streamed_event_does_not_walk_the_whole_chat_and_the_fold_is_kept_when_the_view_stops() =
        runTest {
            val store = FoldReads().apply { log.take(30).forEach { append(it) } }
            val repository = repository(LogBridge(log.take(30)), StreamingSource(log), store)
            val view = backgroundScope.launch { repository.openSession(SESSION).collect {} }
            advanceTimeBy(1_000)
            val walks = repository.foldSizeWalks()

            view.cancel()
            runCurrent()
            store.pagesAfter.clear()
            repository.openSession(SESSION).first { it is SessionLoad.Ready }

            // One walk when the open folded the cache and one when its load ended, none for the 52 streamed events.
            assertTrue(walks <= 2, "walked the whole chat $walks times")
            assertEquals(
                setOf(lastSeq),
                store.pagesAfter.toSet(),
                "the next open starts from the fold kept at the stop",
            )
        }

    private fun TestScope.repository(
        http: HttpTransport,
        source: EventSource,
        store: EventStore,
    ) = SyncingSessionRepository(
        http = http,
        source = source,
        store = store,
        conditions = FakeConditions(),
        credentials = pairedWith(),
        scope = backgroundScope,
        work = StandardTestDispatcher(testScheduler),
        nowMs = { testScheduler.currentTime },
        random = Random(seed = 1),
        onFailed = { failures += it },
    )

    /** Runs the list for one poll and stops it, as when you tap a session in the list. */
    private suspend fun TestScope.pollOnce(repository: SyncingSessionRepository) {
        val list = backgroundScope.launch { repository.sessions().collect {} }
        runCurrent()
        list.cancel()
    }

    private fun SessionLoad.describe(): String =
        when (this) {
            is SessionLoad.Loading -> {
                (if (showProgress) "Loading+spinner" else "Loading") + (session?.title?.let { "($it)" } ?: "")
            }

            is SessionLoad.Ready -> {
                "Ready(${state.lastSeq})"
            }
        }

    /** Your server with [log]: its summary, and every event after `after` in one answer. */
    private class LogBridge(
        private val log: List<Event>,
    ) : HttpTransport {
        override suspend fun execute(request: HttpRequest): HttpResponse {
            if (request.url.endsWith("/sessions/summaries")) {
                val session = checkNotNull(SessionReducer.fold(SESSION, log).session)
                val summaries = listOf(SessionSummary(session, lastSeq = log.last().seq))
                return HttpResponse(
                    OK,
                    protocolJson.encodeToString(ListSerializer(SessionSummary.serializer()), summaries),
                )
            }
            val after = request.url.substringAfter("after=").toLong()
            val rest = log.filter { it.seq > after }
            val backlog = SessionBacklog(rest, rest.lastOrNull()?.seq ?: after, more = false)
            return HttpResponse(OK, protocolJson.encodeToString(SessionBacklog.serializer(), backlog))
        }
    }

    /** A socket that replays [log] after `after`, then stays open. Counts how often it was opened. */
    private class StreamingSource(
        private val log: List<Event>,
    ) : EventSource {
        var opened = 0

        override fun open(
            url: String,
            token: String,
        ) = flow {
            opened++
            val after = url.substringAfter("after=").toLong()
            emit(SocketFrame.Opened)
            log.filter { it.seq > after }.forEach {
                emit(SocketFrame.Text(protocolJson.encodeToString(Event.serializer(), it)))
            }
            awaitCancellation()
        }
    }

    /** A socket that opens and then has nothing to say. */
    private class IdleSource : EventSource {
        override fun open(
            url: String,
            token: String,
        ) = flow {
            emit(SocketFrame.Opened)
            awaitCancellation()
        }
    }

    /** A cache whose folds of the history wait for [folding], as a long history takes a while to read. */
    private class SlowFold(
        private val folding: CompletableDeferred<Unit>,
        private val store: InMemoryEventStore = InMemoryEventStore(),
    ) : EventStore by store {
        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ): List<Event> {
            // A check of one cached event is not a fold.
            if (limit > 1) folding.await()
            return store.eventsPage(sessionId, afterSeq, limit)
        }
    }

    /**
     * A cache that fails writes once a test says so: every write in one batch, and the next [singleFailures] writes of
     * one event, each with [singleError].
     */
    private class FailingWrites(
        private val store: InMemoryEventStore = InMemoryEventStore(),
    ) : EventStore by store {
        var batchesFail = false
        var singleFailures = 0
        var singleError: () -> Exception = ::DiskFull

        override suspend fun append(event: Event) {
            if (singleFailures > 0) {
                singleFailures--
                throw singleError()
            }
            store.append(event)
        }

        override suspend fun appendAll(events: List<Event>) {
            if (batchesFail) throw DiskFull()
            events.forEach { store.append(it) }
        }
    }

    /** A cache whose first [failFirst] folds of the history fail with [error], as a locked database does at times. */
    private class FailingReads(
        private var failFirst: Int,
        private val error: () -> Exception = ::DatabaseLocked,
        private val store: InMemoryEventStore = InMemoryEventStore(),
    ) : EventStore by store {
        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ): List<Event> {
            if (limit > 1 && failFirst > 0) {
                failFirst--
                throw error()
            }
            return store.eventsPage(sessionId, afterSeq, limit)
        }
    }

    /** A cache that notes the `seq` after which each page of a fold is read. */
    private class FoldReads(
        private val store: InMemoryEventStore = InMemoryEventStore(),
    ) : EventStore by store {
        val pagesAfter = mutableListOf<Long>()

        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ): List<Event> {
            // A check of one cached event is not a fold.
            if (limit > 1) pagesAfter += afterSeq
            return store.eventsPage(sessionId, afterSeq, limit)
        }
    }

    // Stand-ins for the platform's SQLite errors, which this module cannot name.
    private class DiskFull : SQLiteException("database or disk is full")

    private class DatabaseLocked : SQLiteException("database is locked")

    // A bug in the store, not a broken cache: what a row that fails to encode would throw.
    private class StoreBug : IllegalStateException("cannot encode the row")

    private companion object {
        const val SESSION = "ses_0"
        const val OK = 200
        val DISK_FULL: String = DiskFull::class.java.name
        val LOCKED: String = DatabaseLocked::class.java.name
    }
}
