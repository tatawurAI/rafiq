package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CatchUpProgress
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Opening a session's chat: a loading state while the socket replays what the cache is missing, then the chat
 * in one state, never a run of messages and working lines streaming in.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class CatchUpTest {
    private val log = turns(count = 100)
    private val lastSeq = log.last().seq

    @Test
    fun a_long_replay_reaches_the_view_as_one_state() =
        runTest {
            val repository = repository(ReplayingSource(log), cachedUpTo = 2, targetSeq = lastSeq)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(2, seen.size, seen.map { it.describe() }.toString())
            assertIs<SessionLoad.Loading>(seen.first())
            val ready = assertIs<SessionLoad.Ready>(seen.last())
            assertEquals(SessionReducer.fold(SESSION, log), ready.state)
            // The first draw shows the final status, not a working line from the middle of the replay.
            assertEquals(AgentState.DONE, ready.state.mainThread?.status)
        }

    @Test
    fun the_chat_shows_once_it_reaches_the_summary_target_and_is_live_after_that() =
        runTest {
            val target = log[log.size / 2].seq
            val repository = repository(ReplayingSource(log), cachedUpTo = 2, targetSeq = target)

            val seen = repository.openSession(SESSION).take(4).toList()

            assertIs<SessionLoad.Loading>(seen[0])
            assertEquals(
                listOf(target, target + 1, target + 2),
                seen.drop(1).map { assertIs<SessionLoad.Ready>(it).state.lastSeq },
            )
        }

    @Test
    fun a_cache_already_at_the_target_shows_at_once() =
        runTest {
            val repository = repository(ReplayingSource(log), cachedUpTo = lastSeq, targetSeq = lastSeq)

            val first =
                repository
                    .openSession(SESSION)
                    .take(1)
                    .toList()
                    .single()

            assertEquals(lastSeq, assertIs<SessionLoad.Ready>(first).state.lastSeq)
        }

    @Test
    fun a_session_with_no_summary_has_nothing_to_wait_for() =
        runTest {
            val repository = repository(ReplayingSource(log), cachedUpTo = 2, targetSeq = null)

            val first =
                repository
                    .openSession(SESSION)
                    .take(1)
                    .toList()
                    .single()

            assertEquals(2, assertIs<SessionLoad.Ready>(first).state.lastSeq)
        }

    @Test
    fun a_socket_that_goes_quiet_short_of_the_target_shows_what_arrived() =
        runTest {
            // The summary is ahead of the log, so the target is never reached.
            val repository = repository(ReplayingSource(log), cachedUpTo = 2, targetSeq = lastSeq + 50)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(2, seen.size, seen.map { it.describe() }.toString())
            assertEquals(lastSeq, assertIs<SessionLoad.Ready>(seen.last()).state.lastSeq)
            assertEquals(500, testScheduler.currentTime, "shown after half a second of quiet")
        }

    @Test
    fun with_your_server_unreachable_the_cached_chat_shows() =
        runTest {
            val source = EventSource { _, _ -> flow { throw IOException("Connection refused.") } }
            val repository = repository(source, cachedUpTo = 20, targetSeq = lastSeq)

            val seen = repository.openSession(SESSION).untilReady()

            assertEquals(2, seen.size, seen.map { it.describe() }.toString())
            assertEquals(20, assertIs<SessionLoad.Ready>(seen.last()).state.lastSeq)
        }

    @Test
    fun a_slow_catch_up_counts_the_updates_and_still_shows_no_partial_chat() =
        runTest {
            // 300 ms a frame: the 100 missing updates take 30 seconds.
            val repository =
                repository(ReplayingSource(log, frameGapMs = 300), cachedUpTo = lastSeq - 100, targetSeq = lastSeq)

            val seen = repository.openSession(SESSION).untilReady()

            val counts = seen.filterIsInstance<SessionLoad.Loading>().mapNotNull { it.progress }
            assertEquals(CatchUpProgress(applied = 33, total = 100), counts.first(), "counting starts at 10 s")
            assertEquals((33L..99L).toList(), counts.map { it.applied })
            assertTrue(counts.all { it.total == 100L })
            assertEquals(1, seen.count { it is SessionLoad.Ready })
            assertEquals(lastSeq, assertIs<SessionLoad.Ready>(seen.last()).state.lastSeq)
        }

    @Test
    fun after_the_chat_shows_a_reconnect_applies_events_one_at_a_time() =
        runTest {
            // The first socket catches up to five events short of the end, and the last five arrive live.
            val caughtUp = lastSeq - 5
            val source = DroppingSource(log, dropAfter = (caughtUp - 2).toInt())
            val repository = repository(source, cachedUpTo = 2, targetSeq = caughtUp)

            val seen = repository.openSession(SESSION).take(7).toList()

            assertIs<SessionLoad.Loading>(seen[0])
            assertEquals(
                (caughtUp..lastSeq).toList(),
                seen.drop(1).map { assertIs<SessionLoad.Ready>(it).state.lastSeq },
            )
            assertEquals(2, source.opens, "the socket reconnected")
        }

    private suspend fun TestScope.repository(
        source: EventSource,
        cachedUpTo: Long,
        targetSeq: Long?,
    ): SyncingSessionRepository {
        val store = InMemoryEventStore()
        log.filter { it.seq <= cachedUpTo }.forEach { store.append(it) }
        val session = checkNotNull(SessionReducer.fold(SESSION, log).session)
        store.replaceSummaries(listOfNotNull(targetSeq?.let { SessionSummary(session, lastSeq = it) }))
        return SyncingSessionRepository(
            http = { throw IOException("This test makes no REST calls.") },
            source = source,
            store = store,
            conditions = FakeConditions(),
            credentials = pairedWith(),
            scope = backgroundScope,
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
            is SessionLoad.Loading -> "Loading($progress)"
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

/** A bridge that replays everything after `after`, [frameGapMs] apart, and then stays open with nothing new. */
private class ReplayingSource(
    private val log: List<Event>,
    private val frameGapMs: Long = 0,
) : EventSource {
    override fun open(
        url: String,
        token: String,
    ) = flow {
        val after = url.substringAfter("after=").toLong()
        emit(SocketFrame.Opened)
        log.filter { it.seq > after }.forEach {
            delay(frameGapMs)
            emit(SocketFrame.Text(it.line()))
        }
        awaitCancellation()
    }
}

/**
 * The first socket replays [dropAfter] events, stays open and quiet for a minute and breaks. The next one sends
 * the rest a second apart, as live events would arrive.
 */
private class DroppingSource(
    private val log: List<Event>,
    private val dropAfter: Int,
) : EventSource {
    var opens = 0
        private set

    override fun open(
        url: String,
        token: String,
    ) = flow {
        val after = url.substringAfter("after=").toLong()
        opens++
        emit(SocketFrame.Opened)
        val replay = log.filter { it.seq > after }
        if (opens == 1) {
            replay.take(dropAfter).forEach { emit(SocketFrame.Text(it.line())) }
            delay(60_000)
            throw IOException("Connection reset.")
        }
        replay.forEach {
            delay(1_000)
            emit(SocketFrame.Text(it.line()))
        }
        awaitCancellation()
    }
}
