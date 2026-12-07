package ai.tatawur.rafiq.bridge.files

import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** File reads that block: they cannot hold more than their threads, nor flood the log. */
@Timeout(30)
class BoundedReaderTest {
    @Test
    fun with_every_thread_stuck_a_read_is_refused_at_once_and_the_log_warned_once_a_minute() {
        var nowMs = 0L
        val warnings = mutableListOf<Long>()
        // A long timeout: a refused read that queued instead would hold this test past its limit.
        val reader = BoundedReader(threads = 1, timeout = 10.minutes, nowMs = { nowMs }, warn = { warnings += nowMs })
        val stuck = CountDownLatch(1)
        val started = CountDownLatch(1)
        Thread {
            reader.read {
                started.countDown()
                stuck.await()
            }
        }.start()
        started.await()

        val refusals =
            listOf(0L, 30_000L, 61_000L).map { at ->
                nowMs = at
                reader.read { "never" }
            }
        stuck.countDown()

        assertEquals(List(3) { BoundedReader.Outcome.Busy }, refusals)
        assertEquals(listOf(0L, 61_000L), warnings)
    }
}
