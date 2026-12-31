package ai.tatawur.rafiq.client.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** The paths of [SharedByKey] where a flow could be left running, or a dead one handed out. */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock.
class SharedByKeyTest {
    private var started = 0
    private var running = 0

    /** Counts its starts and the copies still running, gives [value], and stays. */
    private fun counted(value: Int = 1): Flow<Int> =
        flow {
            started++
            running++
            try {
                emit(value)
                awaitCancellation()
            } finally {
                running--
            }
        }

    @Test
    fun a_flow_that_fails_reaches_its_collector_and_the_next_collector_starts_it_afresh() =
        runTest {
            val shared = SharedByKey<String, Int>(backgroundScope, STOP)
            var fail = true
            val open = {
                flow {
                    started++
                    if (fail) error("broken")
                    emit(2)
                }
            }

            assertFailsWith<IllegalStateException> { shared.flow("a", open = open).first() }
            assertEquals(emptySet(), shared.keys, "a failed flow is forgotten at once")

            fail = false
            assertEquals(2, shared.flow("a", open = open).first())
            assertEquals(2, started)
        }

    @Test
    fun a_flow_that_fails_where_it_starts_leaves_nothing_behind() =
        runTest {
            // Unconfined runs the flow inside its own start, before the start returns.
            val shared =
                SharedByKey<String, Int>(
                    CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Unconfined),
                    STOP,
                )

            assertFailsWith<IllegalStateException> { shared.flow("a") { flow<Int> { error("broken") } }.first() }

            assertEquals(emptySet(), shared.keys)
        }

    @Test
    fun a_collector_that_comes_back_before_the_stop_finds_the_flow_running_and_one_that_does_not_starts_it_again() =
        runTest {
            val shared = SharedByKey<String, Int>(backgroundScope, STOP)
            shared.flow("a") { counted() }.first()

            advanceTimeBy(STOP - 1.seconds)
            shared.flow("a") { counted() }.first()
            assertEquals(1, started, "came back in time")

            advanceTimeBy(STOP + 1.seconds)
            runCurrent()
            assertEquals(0, running, "stopped once left alone")
            assertEquals(emptySet(), shared.keys)
            shared.flow("a") { counted() }.first()
            assertEquals(2, started)
        }

    @Test
    fun a_retired_key_stops_at_once_and_is_never_started_again_while_not_current() =
        runTest {
            val shared = SharedByKey<String, Int>(backgroundScope, STOP)
            var current = setOf("a")
            val first = CompletableDeferred<Int>()
            backgroundScope.launch {
                shared.flow("a", { it in current }) { counted() }.collect { first.complete(it) }
            }
            runCurrent()
            assertEquals(1, first.await())

            current = setOf("b")
            shared.retire { it !in current }
            runCurrent()
            assertEquals(0, running)

            // A collector that still asks for the retired key, as one racing the retire does, starts nothing.
            backgroundScope.launch { shared.flow("a", { it in current }) { counted() }.collect {} }
            runCurrent()
            assertEquals(1, started)
            assertEquals(emptySet(), shared.keys)
        }

    @Test
    fun a_collector_of_a_key_gone_stale_does_not_join_its_flow_while_it_still_runs() =
        runTest {
            val shared = SharedByKey<String, Int>(backgroundScope, STOP)
            var current = setOf("a")
            backgroundScope.launch { shared.flow("a", { it in current }) { counted(7) }.collect {} }
            runCurrent()

            // The key has gone stale, and nothing has retired its flow yet.
            current = emptySet()
            val joined = withTimeoutOrNull(1.seconds) { shared.flow("a", { it in current }) { counted(7) }.first() }

            assertEquals(null, joined, "no value of what ended")
            assertEquals(1, running, "the old flow is left to whoever retires it")
        }

    @Test
    fun a_collector_that_is_slow_does_not_hold_up_the_others() =
        runTest {
            val shared = SharedByKey<String, Int>(backgroundScope, STOP)
            val values = MutableStateFlow(0)
            val busy = CompletableDeferred<Unit>()
            val fast = mutableListOf<Int>()
            backgroundScope.launch { shared.flow("a") { values }.collect { busy.await() } }
            backgroundScope.launch { shared.flow("a") { values }.collect { fast += it } }
            runCurrent()

            (1..100).forEach {
                values.value = it
                runCurrent()
            }

            assertEquals(100, fast.last(), "the busy one never answered, and this one kept up")
        }

    private companion object {
        val STOP = 5.seconds
    }
}
