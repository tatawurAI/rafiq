package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.Event
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The kept folds on their own: what they hold, for which server, and how much. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent drives the background load to its wait.
class SessionFoldsTest {
    private val log = FastOpenTest.turns("ses_0", count = 20)

    @Test
    fun a_kept_fold_with_the_events_after_it_equals_a_full_fold() =
        runTest {
            val folds = SessionFolds(storeWith(log), PAIRED)

            folds.put(SessionReducer.fold("ses_0", log.take(17)), PAIRED)

            assertEquals(SessionReducer.fold("ses_0", log), folds.current("ses_0", PAIRED))
        }

    @Test
    fun a_cache_that_lost_what_the_fold_holds_is_folded_again_from_scratch() =
        runTest {
            val store = storeWith(log)
            val folds = SessionFolds(store, PAIRED)
            folds.current("ses_0", PAIRED)

            store.clear()

            assertEquals(SessionScreenState("ses_0"), folds.current("ses_0", PAIRED))
        }

    @Test
    fun a_load_that_finishes_after_the_pairing_changed_cannot_bring_its_fold_back() {
        val folds = SessionFolds(InMemoryEventStore(), PAIRED)
        val fold = SessionReducer.fold("ses_0", log)
        folds.put(fold, PAIRED)

        folds.pairWith("https://other.example.ts.net")
        folds.put(fold, PAIRED)

        assertNull(folds.peek("ses_0"))
    }

    @Test
    fun the_least_recently_used_fold_goes_first_when_the_folds_pass_their_budget() {
        val one = SessionReducer.fold("ses_1", FastOpenTest.turns("ses_1", count = 20))
        val two = SessionReducer.fold("ses_2", FastOpenTest.turns("ses_2", count = 20))
        val folds = SessionFolds(InMemoryEventStore(), PAIRED, budgetBytes = one.estimatedBytes() + 1)

        folds.put(one, PAIRED)
        folds.put(two, PAIRED)

        assertNull(folds.peek("ses_1"))
        assertEquals(two, folds.peek("ses_2"))
    }

    @Test
    fun a_fold_bigger_than_the_whole_budget_is_not_kept() {
        val small = SessionReducer.fold("ses_0", log.take(10))
        val big = SessionReducer.fold("ses_0", log)
        val folds = SessionFolds(InMemoryEventStore(), PAIRED, budgetBytes = small.estimatedBytes())
        folds.put(small, PAIRED)

        folds.put(big, PAIRED)

        assertNull(folds.peek("ses_0"), "neither the big fold nor the older small one")
    }

    @Test
    fun a_view_stops_a_background_load_and_nothing_is_left_behind() =
        runTest {
            val folds = SessionFolds(InMemoryEventStore(), PAIRED)
            var background: String? = "running"
            launch { background = folds.inBackground("ses_0") { awaitCancellation() } }
            runCurrent()

            val viewed = folds.inView("ses_0") { "viewed" }
            runCurrent()

            assertEquals("viewed", viewed)
            assertNull(background, "the background load gave way")
            assertEquals(0, folds.loadsInUse())
        }

    private suspend fun storeWith(events: List<Event>) = InMemoryEventStore().apply { events.forEach { append(it) } }

    private companion object {
        const val PAIRED = "https://bridge.example.ts.net"
    }
}
