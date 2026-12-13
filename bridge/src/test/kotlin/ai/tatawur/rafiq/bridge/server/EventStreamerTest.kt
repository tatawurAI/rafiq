package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.store.SlowConsumerException
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.fail

@Timeout(60)
class EventStreamerTest {
    @TempDir
    lateinit var dir: Path

    private val opened = mutableListOf<EventLog>()

    @AfterEach
    fun closeLogs() = opened.forEach(EventLog::close)

    private fun open() =
        EventLog
            .open(dir, Dispatchers.IO.limitedParallelism(1))
            .also(opened::add)
            .also { runBlocking { it.seed() } }

    private fun delta(n: Int) = EventPayload.MessageDelta(messageId = "m", threadId = "main", text = "d$n")

    @Test
    fun events_appended_while_replaying_arrive_once_and_in_order() =
        runBlocking {
            val log = open()
            val seen = mutableListOf<Long>()
            val fourSeen = CompletableDeferred<Unit>()
            val fiveSeen = CompletableDeferred<Unit>()
            val streaming =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    // One event per page, so events 3 and 4 are both read by a later replay page and
                    // buffered by the live subscription: the streamer must send each only once.
                    EventStreamer(log, pageSize = 1).stream("ses_1", 0) { event ->
                        seen += event.seq
                        if (event.seq == 1L) repeat(2) { log.append("ses_1", delta(it)) }
                        if (seen.size == 4) fourSeen.complete(Unit)
                        if (seen.size == 5) fiveSeen.complete(Unit)
                    }
                }

            fourSeen.await()
            log.append("ses_1", delta(2))
            fiveSeen.await()
            streaming.cancel()

            assertEquals(listOf(1L, 2, 3, 4, 5), seen)
        }

    @Test
    fun a_client_that_stops_reading_live_events_is_cut_off_without_holding_up_appends_or_other_readers() =
        runBlocking {
            val log = open()
            val replayed = CompletableDeferred<Unit>()
            val blocked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val slow =
                async {
                    runCatching {
                        // It reads the replay of the two seeded events, then stops at the first live one.
                        EventStreamer(log, bufferSize = 2).stream("ses_1", 0) { event ->
                            if (event.seq == 2L) replayed.complete(Unit)
                            if (event.seq == 3L) {
                                blocked.complete(Unit)
                                release.await()
                            }
                        }
                    }.exceptionOrNull()
                }
            replayed.await()
            // The streamer subscribes once its replay finds nothing more. A replay that stalls holds no buffer, so
            // only a reader that stalls on live events is cut off.
            delay(SUBSCRIBE_WAIT_MS)
            log.append("ses_1", delta(0))
            blocked.await()
            val healthy = log.subscribe("ses_1", capacity = 100)

            repeat(5) { log.append("ses_1", delta(it)) }

            assertEquals((4L..8L).toList(), List(5) { healthy.events.receive().seq })
            release.complete(Unit)
            val outcome =
                try {
                    withTimeout(SLOW_CLIENT_WAIT_MS) { slow.await() }
                } catch (_: TimeoutCancellationException) {
                    slow.cancel()
                    fail("The stalled reader was never cut off, so a slow client can hold a stream open.")
                }
            assertFailsWith<SlowConsumerException> { outcome?.let { throw it } }
            healthy.close()
        }

    private companion object {
        // Generous for a loaded machine. It only bounds the failure case, where the reader is never cut off.
        const val SLOW_CLIENT_WAIT_MS = 10_000L

        // Far longer than one empty page read and a subscribe on an idle machine.
        const val SUBSCRIBE_WAIT_MS = 1_000L
    }

    // Seen on the phone: opening a busy session replays its whole log, and the events the session added meanwhile
    // overflowed the live buffer, so the bridge cut Chat off as too slow and it showed the link as lost.
    @Test
    fun a_busy_session_does_not_overflow_the_live_buffer_while_a_slow_phone_replays_its_log() =
        runBlocking {
            val log = open()
            repeat(20) { log.append("ses_1", delta(it)) }
            val last = log.after("ses_1", 0, 1000).last().seq
            val seen = mutableListOf<Long>()
            val caughtUp = CompletableDeferred<Unit>()
            val liveArrived = CompletableDeferred<Unit>()
            val streaming =
                async {
                    runCatching {
                        EventStreamer(log, bufferSize = 4, pageSize = 5).stream("ses_1", 0) { event ->
                            seen += event.seq
                            // Each replayed event takes long enough for the session to add two more.
                            if (event.seq <= last) repeat(2) { log.append("ses_1", delta(it)) }
                            // Every original event added two, so the replay ends at three times where the log started.
                            if (event.seq == last * 3) caughtUp.complete(Unit)
                            if (event.seq == last * 3 + 1) liveArrived.complete(Unit)
                        }
                    }.exceptionOrNull()
                }
            withTimeout(10_000) { caughtUp.await() }
            delay(SUBSCRIBE_WAIT_MS)
            log.append("ses_1", delta(99))
            val outcome =
                withTimeout(10_000) {
                    select {
                        liveArrived.onAwait { null }
                        streaming.onAwait { it ?: IllegalStateException("The stream ended.") }
                    }
                }
            streaming.cancel()

            assertNull(outcome, "the stream was cut off: $outcome")
            assertEquals(seen.sorted(), seen, "in order")
            assertEquals(seen.toSet().size, seen.size, "each once")
        }
}
