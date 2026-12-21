package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Opening a session's chat (ADR 0020): a loading state while its history loads in one request, then the chat in
 * one state, then the socket for what comes next. Never a run of messages and working lines streaming in.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class CatchUpTest {
    private val log = turns(count = 100)
    private val lastSeq = log.last().seq
    private val whole = SessionReducer.fold(SESSION, log)

    @Test
    fun the_history_arrives_in_one_request_and_reaches_the_view_as_one_state() =
        runTest {
            val bridge = BacklogBridge(log)
            val store = InMemoryEventStore()
            val repository = repository(bridge, ReplayingSource(log), store, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Ready($lastSeq)"), seen.map { it.describe() })
            val ready = assertIs<SessionLoad.Ready>(seen.last())
            assertEquals(whole, ready.state)
            // The first draw shows the final status, not a working line from the middle of the history.
            assertEquals(AgentState.DONE, ready.state.mainThread?.status)
            // One event early, to check the cache still matches your server's log.
            assertEquals(listOf(1L), bridge.requestedAfter)
            assertEquals(log.map { it.seq }, store.events(SESSION).map { it.seq })
        }

    @Test
    fun the_socket_opens_after_the_history_and_its_events_apply_one_at_a_time() =
        runTest {
            val loadedUpTo = lastSeq - 5
            val bridge = BacklogBridge(log.filter { it.seq <= loadedUpTo })
            val source = ReplayingSource(log, frameGapMs = 1_000)
            val repository = repository(bridge, source, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).take(7).toList()

            assertEquals(
                listOf("Loading") + (loadedUpTo..lastSeq).map { "Ready($it)" },
                seen.map { it.describe() },
            )
            assertEquals(listOf(loadedUpTo), source.requestedAfter)
        }

    @Test
    fun a_capped_answer_is_followed_until_the_bridge_has_no_more() =
        runTest {
            val bridge = BacklogBridge(log, pageSize = 150)
            val repository = repository(bridge, ReplayingSource(log), cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Ready($lastSeq)"), seen.map { it.describe() })
            assertEquals(listOf(1L, 151L, 301L), bridge.requestedAfter)
        }

    @Test
    fun an_older_bridge_without_the_route_replays_over_the_socket_and_still_shows_once() =
        runTest {
            val source = ReplayingSource(log)
            val repository = repository(BacklogBridge(log, routeExists = false), source, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Loading+spinner", "Ready($lastSeq)"), seen.map { it.describe() })
            assertEquals(whole, assertIs<SessionLoad.Ready>(seen.last()).state)
            assertEquals(listOf(2L), source.requestedAfter)
            assertEquals(1_500, testScheduler.currentTime, "shown after a second and a half of quiet")
        }

    @Test
    fun with_your_server_out_of_reach_the_cached_chat_shows() =
        runTest {
            val http = HttpTransport { throw IOException("Network is unreachable") }
            val source = EventSource { _, _ -> flow { throw IOException("Network is unreachable") } }
            val repository = repository(http, source, cachedUpTo = 20)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Ready(20)"), seen.map { it.describe() })
        }

    @Test
    fun an_answer_that_skips_a_seq_hands_over_to_the_socket_at_the_gap() =
        runTest {
            val bridge = BacklogBridge(log.filter { it.seq != 50L })
            val source = ReplayingSource(log)
            val store = InMemoryEventStore()
            val repository = repository(bridge, source, store, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Loading+spinner", "Ready($lastSeq)"), seen.map { it.describe() })
            assertEquals(listOf(49L), source.requestedAfter)
            assertEquals(log.map { it.seq }, store.events(SESSION).map { it.seq })
        }

    @Test
    fun an_answer_that_says_more_but_moves_nothing_ends_the_loop() =
        runTest {
            val requests = mutableListOf<String>()
            val stuck =
                HttpTransport { request ->
                    requests += request.url
                    val after = request.url.substringAfter("after=").toLong()
                    val backlog = SessionBacklog(emptyList(), after, more = true)
                    HttpResponse(200, protocolJson.encodeToString(SessionBacklog.serializer(), backlog))
                }
            val source = ReplayingSource(log)
            val repository = repository(stuck, source, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Loading+spinner", "Ready($lastSeq)"), seen.map { it.describe() })
            assertEquals(1, requests.size, requests.toString())
            assertEquals(listOf(2L), source.requestedAfter, "the socket replayed instead")
        }

    @Test
    fun a_refused_token_shows_the_cached_chat_and_asks_you_to_pair_again() =
        runTest {
            val refused = HttpTransport { HttpResponse(401, """{"error":{"code":"unauthorized","message":"No."}}""") }
            val source = EventSource { _, _ -> flow<SocketFrame> { throw HandshakeRejectedException(401) } }
            val repository = repository(refused, source, cachedUpTo = 20)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Ready(20)"), seen.map { it.describe() })
            assertEquals(ConnectionState.Unauthorized, repository.connection.value)
        }

    @Test
    fun a_failing_route_falls_back_to_the_socket() =
        runTest {
            val failing = HttpTransport { HttpResponse(500, """{"error":{"code":"internal_error","message":"No."}}""") }
            val source = ReplayingSource(log)
            val repository = repository(failing, source, cachedUpTo = 2)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(listOf("Loading", "Loading+spinner", "Ready($lastSeq)"), seen.map { it.describe() })
            assertEquals(listOf(2L), source.requestedAfter)
        }

    @Test
    fun a_long_answer_folds_to_its_final_state_and_stops_at_a_gap() {
        val start = SessionReducer.fold(SESSION, log.take(2))

        val folded = foldAnswer(start, log.drop(2))
        val gapped = foldAnswer(start, log.drop(2).filter { it.seq != 50L })

        assertEquals(FoldedAnswer(whole, log.drop(2), gap = false), folded)
        assertEquals(49, gapped.state.lastSeq)
        assertEquals(true, gapped.gap)
        assertEquals((3L..49L).toList(), gapped.applied.map { it.seq })
    }

    private suspend fun TestScope.repository(
        http: HttpTransport,
        source: EventSource,
        store: InMemoryEventStore = InMemoryEventStore(),
        cachedUpTo: Long,
    ): SyncingSessionRepository {
        log.filter { it.seq <= cachedUpTo }.forEach { store.append(it) }
        return SyncingSessionRepository(
            http = http,
            source = source,
            store = store,
            conditions = FakeConditions(),
            credentials = pairedWith(),
            scope = backgroundScope,
            work = StandardTestDispatcher(testScheduler),
            nowMs = { testScheduler.currentTime },
            random = Random(seed = 1),
        )
    }

    private suspend fun Flow<SessionLoad>.untilReady(): List<SessionLoad> =
        transformWhile {
            emit(it)
            it !is SessionLoad.Ready
        }.toList()

    private fun SessionLoad.describe(): String =
        when (this) {
            is SessionLoad.Loading -> if (showProgress) "Loading+spinner" else "Loading"
            is SessionLoad.Ready -> "Ready(${state.lastSeq})"
        }

    private companion object {
        const val SESSION = "ses_weather"

        /** A session and its main thread, then [count] turns: a prompt, working, a reply, done. */
        fun turns(count: Int): List<Event> {
            val lines =
                mutableListOf(
                    """{"type":"session_updated","session":{"id":"$SESSION","agent":"claude-code",""" +
                        """"project_path":"/work/weather-app","title":"weather-app","status":"done",""" +
                        """"created_at_ms":1763600000000,"updated_at_ms":1763600000000}}""",
                    """{"type":"thread_updated","thread":{"id":"main","session_id":"$SESSION","kind":"main",""" +
                        """"title":"weather-app","status":"done"}}""",
                )
            repeat(count) { turn ->
                lines += """{"type":"message","id":"user:$turn","thread_id":"main","role":"user",""" +
                    """"content":[{"type":"text","text":"Step $turn."}]}"""
                lines += """{"type":"status_changed","thread_id":"main","state":"working"}"""
                lines += """{"type":"message","id":"agent:$turn","thread_id":"main","role":"agent",""" +
                    """"content":[{"type":"markdown","markdown":"Done with step $turn."}]}"""
                lines += """{"type":"status_changed","thread_id":"main","state":"done"}"""
            }
            return lines.mapIndexed { index, payload ->
                val seq = index + 1L
                protocolJson.decodeFromString(
                    Event.serializer(),
                    """{"session_id":"$SESSION","seq":$seq,"ts_ms":${1763600000000 + seq},"payload":$payload}""",
                )
            }
        }
    }
}

private fun Event.line() = protocolJson.encodeToString(Event.serializer(), this)

/**
 * A bridge's `GET /sessions/{id}/events`, answering [pageSize] events at a time from [log]. Without the route it
 * answers 404 as an older bridge does.
 */
private class BacklogBridge(
    private val log: List<Event>,
    private val pageSize: Int = Int.MAX_VALUE,
    private val routeExists: Boolean = true,
) : HttpTransport {
    val requestedAfter = mutableListOf<Long>()

    override suspend fun execute(request: HttpRequest): HttpResponse {
        check("/sessions/ses_weather/events?after=" in request.url) { "Unexpected call: ${request.url}" }
        if (!routeExists) return HttpResponse(NOT_FOUND, """{"error":{"code":"not_found","message":"No route."}}""")
        val after = request.url.substringAfter("after=").toLong()
        requestedAfter += after
        val rest = log.filter { it.seq > after }
        val page = rest.take(pageSize)
        val backlog = SessionBacklog(page, page.lastOrNull()?.seq ?: after, more = rest.size > page.size)
        return HttpResponse(OK, protocolJson.encodeToString(SessionBacklog.serializer(), backlog))
    }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404
    }
}

/** A bridge's socket that replays everything after `after`, [frameGapMs] apart, then stays open. */
private class ReplayingSource(
    private val log: List<Event>,
    private val frameGapMs: Long = 0,
) : EventSource {
    val requestedAfter = mutableListOf<Long>()

    override fun open(
        url: String,
        token: String,
    ) = flow {
        val after = url.substringAfter("after=").toLong()
        requestedAfter += after
        emit(SocketFrame.Opened)
        log.filter { it.seq > after }.forEach {
            delay(frameGapMs)
            emit(SocketFrame.Text(it.line()))
        }
        awaitCancellation()
    }
}
