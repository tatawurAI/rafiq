package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** One run of a system tool serves every caller of its second, and a fresh look never reuses an older run. */
class SharedLookTest {
    @Test
    fun callers_that_ask_while_a_run_is_under_way_wait_for_it_instead_of_starting_their_own() =
        runTest {
            var runs = 0
            val look =
                SharedLook(1.seconds, { testScheduler.currentTime * 1_000_000 }) {
                    runs++
                    delay(100)
                    runs
                }

            val answers = (1..10).map { async { look.get() } }.awaitAll()

            assertEquals(List(10) { 1 }, answers)
            assertEquals(1, runs)
        }

    @Test
    fun a_result_older_than_its_max_age_is_taken_again_and_a_fresh_look_always_is() =
        runTest {
            var runs = 0
            val look = SharedLook(1.seconds, { testScheduler.currentTime * 1_000_000 }) { ++runs }

            assertEquals(1, look.get())
            delay(500)
            assertEquals(1, look.get())
            assertEquals(2, look.get(fresh = true))
            delay(1_001)
            assertEquals(3, look.get())
        }
}
