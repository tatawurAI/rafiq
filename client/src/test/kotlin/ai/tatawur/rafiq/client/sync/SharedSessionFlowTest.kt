package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * Everything that follows one session, its view and the helpers for port Open, links, previews and sign-ins, shares
 * one flow: one socket, one load and one fold. The flow lives while anything follows the session and a moment after,
 * closes its socket in the background, and ends with the pairing it was opened for.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class SharedSessionFlowTest {
    private val lastSeq = FastOpenTest.turns(SESSION, TURNS).last().seq

    @Test
    fun the_view_and_its_helpers_share_one_socket_and_one_load() =
        runTest {
            val bridge = GrowingBridge(TURNS)
            val source = CountingSource()
            val repository = repository(bridge, source)

            backgroundScope.launch { repository.openSession(SESSION).collect {} }
            runCurrent()
            // A preview browser and a sign-in browser follow the session for as long as they are open.
            backgroundScope.launch { repository.session(SESSION).collect {} }
            backgroundScope.launch { repository.session(SESSION).collect {} }
            // A tapped link waits for its card.
            val linked = repository.session(SESSION).first { it.lastSeq == lastSeq }
            runCurrent()

            assertEquals(lastSeq, linked.lastSeq)
            assertEquals(1, source.opened.size, "one socket")
            assertEquals(1, source.live)
            assertEquals(1, bridge.requests.size, "one load")
        }

    @Test
    fun a_second_view_gets_the_ready_chat_at_once_without_asking_again() =
        runTest {
            val bridge = GrowingBridge(TURNS)
            val repository = repository(bridge, CountingSource())
            backgroundScope.launch { repository.openSession(SESSION).collect {} }
            runCurrent()

            val again = repository.openSession(SESSION).first()

            assertEquals("Ready($lastSeq)", again.describe())
            assertEquals(1, bridge.requests.size)
        }

    @Test
    fun the_background_closes_the_socket_and_the_return_catches_up_in_one_request_without_loading() =
        runTest {
            val bridge = GrowingBridge(TURNS)
            val source = CountingSource()
            val conditions = FakeConditions()
            val repository = repository(bridge, source, conditions = conditions)
            val seen = mutableListOf<String>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it.describe() } }
            runCurrent()
            assertEquals(listOf("Loading", "Ready($lastSeq)"), seen)

            conditions.visible.value = false
            runCurrent()
            assertEquals(0, source.live, "no socket in the background")

            // The agent carried on while the app was away.
            bridge.turns = TURNS + 5
            val newest = FastOpenTest.turns(SESSION, bridge.turns).last().seq
            advanceTimeBy(60.seconds)
            conditions.visible.value = true
            runCurrent()

            assertEquals(listOf("Loading", "Ready($lastSeq)", "Ready($newest)"), seen, "one state, never loading")
            assertEquals(listOf(0L, lastSeq - 1), bridge.requests, "one request on return")
            assertEquals(listOf(lastSeq, newest), source.opened.map { it.after }, "the socket opens after the load")
            assertEquals(1, source.live)
        }

    @Test
    fun a_new_pairing_closes_the_old_socket_at_once_and_the_view_carries_on_with_the_new_one() =
        runTest {
            val source = CountingSource()
            val credentials = pairedWith("first-token")
            val repository = repository(GrowingBridge(TURNS), source, credentials = credentials)
            val seen = mutableListOf<SessionLoad>()
            backgroundScope.launch { repository.openSession(SESSION).collect { seen += it } }
            runCurrent()

            credentials.value = BridgeCredentials("https://bridge.example.ts.net", "second-token")
            runCurrent()

            assertEquals(listOf("first-token", "second-token"), source.opened.map { it.token })
            assertEquals(1, source.live, "the old token's socket closed")
            assertEquals(lastSeq, (seen.last() as SessionLoad.Ready).state.lastSeq)
            val key = repository.liveKeys().single()
            assertFalse("token" in key.toString(), "a key never prints a token: $key")
        }

    @Test
    fun unpairing_closes_the_socket_at_once() =
        runTest {
            val source = CountingSource()
            val credentials = pairedWith()
            val repository = repository(GrowingBridge(TURNS), source, credentials = credentials)
            backgroundScope.launch { repository.openSession(SESSION).collect {} }
            runCurrent()
            assertEquals(1, source.live)

            credentials.value = null
            runCurrent()

            assertEquals(0, source.live)
            assertEquals(1, source.opened.size)
        }

    @Test
    fun a_session_left_alone_keeps_its_socket_for_a_moment_and_then_leaves_nothing_behind() =
        runTest {
            val ids = listOf("ses_a", "ses_b", "ses_c")
            val bridge = GrowingBridge(TURNS)
            val source = CountingSource()
            val repository = repository(bridge, source)
            for (id in ids) {
                val view = backgroundScope.launch { repository.openSession(id).collect {} }
                runCurrent()
                view.cancel()
            }
            runCurrent()
            assertEquals(3, source.live, "each kept for a moment, as across a configuration change")

            advanceTimeBy(4.seconds)
            backgroundScope.launch { repository.openSession("ses_c").collect {} }
            runCurrent()
            assertEquals(3, bridge.requests.size, "coming straight back finds ses_c running")

            advanceTimeBy(2.seconds)
            assertEquals(listOf("ses_c"), repository.liveKeys().map { it.sessionId }, "the others are forgotten")
            assertEquals(1, source.live, "the others closed")
            assertEquals(3, source.opened.size, "nothing opened again")
        }

    @Test
    fun sessions_opened_and_left_leave_no_flow_state_or_socket_behind() =
        runTest {
            val source = CountingSource()
            val repository = repository(GrowingBridge(TURNS), source)
            repeat(20) { index ->
                repository.openSession("ses_$index").first { it is SessionLoad.Ready }
            }

            advanceTimeBy(10.seconds)

            assertEquals(emptySet(), repository.liveKeys())
            assertEquals(0, source.live)
        }

    private fun TestScope.repository(
        http: HttpTransport,
        source: EventSource,
        conditions: FakeConditions = FakeConditions(),
        credentials: MutableStateFlow<BridgeCredentials?> = pairedWith(),
    ) = SyncingSessionRepository(
        http = http,
        source = source,
        store = InMemoryEventStore(),
        conditions = conditions,
        credentials = credentials,
        scope = backgroundScope,
        work = StandardTestDispatcher(testScheduler),
        nowMs = { testScheduler.currentTime },
        random = Random(seed = 1),
    )

    private fun SessionLoad.describe(): String =
        when (this) {
            is SessionLoad.Loading -> "Loading"
            is SessionLoad.Ready -> "Ready(${state.lastSeq})"
        }

    /**
     * Your server's `GET /sessions/{id}/events` for a session of [turns] turns, which a test can grow. Every session
     * has as many.
     */
    private class GrowingBridge(
        var turns: Int,
    ) : HttpTransport {
        val requests = mutableListOf<Long>()

        override suspend fun execute(request: HttpRequest): HttpResponse {
            val id = request.url.substringAfter("/sessions/").substringBefore("/events")
            val after = request.url.substringAfter("after=").toLong()
            requests += after
            val events = FastOpenTest.turns(id, turns).filter { it.seq > after }
            val backlog = SessionBacklog(events, events.lastOrNull()?.seq ?: after, more = false)
            return HttpResponse(OK, protocolJson.encodeToString(SessionBacklog.serializer(), backlog))
        }
    }

    /** A socket that opens and stays quiet, counting the sockets opened and those still open. */
    private class CountingSource : EventSource {
        data class Opened(
            val token: String,
            val after: Long,
        )

        val opened = mutableListOf<Opened>()
        var live = 0

        override fun open(
            url: String,
            token: String,
        ) = flow {
            opened += Opened(token, url.substringAfter("after=").toLong())
            live++
            try {
                emit(SocketFrame.Opened)
                awaitCancellation()
            } finally {
                live--
            }
        }
    }

    private companion object {
        const val SESSION = "ses_weather"
        const val TURNS = 10
        const val OK = 200
    }
}
