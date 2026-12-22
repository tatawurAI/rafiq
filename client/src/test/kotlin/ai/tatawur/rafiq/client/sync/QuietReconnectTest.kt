package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Paths
import kotlin.io.path.readLines
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seen on the phone: Chat said the link was lost again and again while Terminal, on the same network, kept working.
 * A socket that worked and then broke while the phone still has a network opens again at once, and the screen does
 * not say the link is lost unless the new socket fails as well.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class QuietReconnectTest {
    private val lines =
        Paths
            .get(checkNotNull(javaClass.getResource("/events/handwritten/turn-with-approval.jsonl")).toURI())
            .readLines()
            .filter { it.isNotBlank() }
    private val log = lines.map { protocolJson.decodeFromString(Event.serializer(), it) }
    private val sessionId = log.first().sessionId

    @Test
    fun a_socket_that_delivered_events_and_broke_reopens_without_saying_the_link_is_lost() =
        runTest {
            val (states, repository) = repository(BreakingSource(lines, breakAfter = 3))

            repository.session(sessionId).first { it.lastSeq == log.last().seq }

            assertTrue(states.none { it is ConnectionState.Offline }, states.toString())
        }

    @Test
    fun a_quiet_socket_that_was_open_a_while_and_broke_also_reopens_quietly() =
        runTest {
            val (states, repository) = repository(BreakingSource(lines, breakAfter = 0, openFor = 60_000))

            repository.session(sessionId).first { it.lastSeq == log.last().seq }

            assertTrue(states.none { it is ConnectionState.Offline }, states.toString())
        }

    @Test
    fun a_socket_that_opens_and_breaks_at_once_still_says_so_and_backs_off() =
        runTest {
            val (states, repository) = repository(BreakingSource(lines, breakAfter = 0, openFor = 0))

            repository.session(sessionId).first { it.lastSeq == log.last().seq }

            assertEquals(1, states.count { it is ConnectionState.Offline }, states.toString())
        }

    private fun kotlinx.coroutines.test.TestScope.repository(
        source: BreakingSource,
    ): Pair<List<ConnectionState>, SyncingSessionRepository> {
        val repository =
            SyncingSessionRepository(
                http = { throw IOException("This test makes no REST calls.") },
                source = source,
                store = InMemoryEventStore(),
                conditions = FakeConditions(),
                credentials = MutableStateFlow(BridgeCredentials("https://bridge.example.ts.net", "test-token")),
                scope = backgroundScope,
                work = StandardTestDispatcher(testScheduler),
                nowMs = { testScheduler.currentTime },
                random = Random(seed = 1),
            )
        val states = mutableListOf<ConnectionState>()
        backgroundScope.launch { repository.connection.collect { states += it } }
        return states to repository
    }
}

/**
 * The first socket stays open for [openFor] ms, delivers [breakAfter] events and breaks. The next one replays the
 * rest and stays open.
 */
private class BreakingSource(
    private val log: List<String>,
    private val breakAfter: Int,
    private val openFor: Long = 0,
) : ai.tatawur.rafiq.client.sync.EventSource {
    private var connections = 0

    override fun open(
        url: String,
        token: String,
    ) = flow {
        val after = url.substringAfter("after=").toLong()
        connections++
        emit(SocketFrame.Opened)
        val replay = log.filter { protocolJson.decodeFromString(Event.serializer(), it).seq > after }
        if (connections == 1) {
            replay.take(breakAfter).forEach { emit(SocketFrame.Text(it)) }
            delay(openFor)
            throw IOException("Connection reset.")
        }
        replay.forEach { emit(SocketFrame.Text(it)) }
        awaitCancellation()
    }
}
