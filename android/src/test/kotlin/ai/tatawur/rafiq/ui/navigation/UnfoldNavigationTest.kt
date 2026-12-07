package ai.tatawur.rafiq.ui.navigation

import ai.tatawur.rafiq.ui.fold.CoverReturn
import ai.tatawur.rafiq.ui.fold.CoverReturns
import ai.tatawur.rafiq.ui.fold.OnScreen
import ai.tatawur.rafiq.ui.fold.StayReason
import ai.tatawur.rafiq.ui.fold.UnfoldLanding
import ai.tatawur.rafiq.ui.fold.forgets
import ai.tatawur.rafiq.widget.CoverShown
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The path RafiqNavHost and MainActivity take on an unfold, without Compose: the activity's stop and start feed
// CoverReturns, the current screen and its draft give OnScreen, the landing is decided and then handled.
class UnfoldNavigationTest {
    private val closedAtMs = 1_000_000L
    private val nowMs = closedAtMs + 40_000
    private val shown = CoverShown("weather-app", closedAtMs + 30_000, tapped = false)
    private val drafts = DraftFlags()
    private val handled = mutableListOf<Pair<CoverReturn, UnfoldLanding>>()
    private val forgotten = mutableListOf<String>()

    private fun unfoldOnto(
        route: String,
        sessionId: String? = null,
        entryId: String = "entry-1",
    ): Pair<CoverReturns, CoverReturn> {
        val returns = CoverReturns()
        returns.left(closedAtMs)
        returns.returned(shown)
        val back = returns.pending.value ?: error("no return")
        val onScreen = onScreen(route, sessionId, entryId, drafts) ?: error("no screen")
        val landing = UnfoldLanding.decide(back, nowMs, onScreen, openPending = false)
        handled.add(back to landing)
        returns.handled(back)
        landing.forgets(back)?.let(forgotten::add)
        return returns to back
    }

    @Test
    fun unfolding_onto_the_session_list_opens_the_session_and_hands_it_off_once() {
        val (returns, back) = unfoldOnto(Routes.SESSIONS)

        assertEquals(back to UnfoldLanding.Open("weather-app"), handled.single())
        assertEquals(listOf("weather-app"), forgotten)
        assertNull(returns.pending.value)
    }

    @Test
    fun a_draft_on_the_session_screen_keeps_you_there_and_the_entry_is_still_forgotten() {
        drafts.report("entry-1", hasDraft = true)

        unfoldOnto(Routes.SESSION, sessionId = "docs-site")

        assertEquals(UnfoldLanding.Stay(StayReason.DRAFT), handled.single().second)
        assertEquals(listOf("weather-app"), forgotten)
    }

    @Test
    fun unfolding_onto_the_same_session_without_a_draft_lands_at_its_latest_event() {
        drafts.report("entry-1", hasDraft = false)

        unfoldOnto(Routes.SESSION, sessionId = "weather-app")

        assertEquals(UnfoldLanding.Latest("weather-app"), handled.single().second)
    }

    @Test
    fun a_draft_belongs_to_one_back_stack_entry_not_to_every_screen_of_its_session() {
        drafts.report("entry-1", hasDraft = true)

        unfoldOnto(Routes.SESSION, sessionId = "weather-app", entryId = "entry-2")

        assertEquals(UnfoldLanding.Latest("weather-app"), handled.single().second)
    }

    @Test
    fun a_destroyed_entry_no_longer_holds_a_draft() {
        drafts.report("entry-1", hasDraft = true)
        drafts.forget("entry-1")

        assertFalse(drafts.hasDraft("entry-1"))
    }

    @Test
    fun an_entry_asks_to_be_watched_for_its_end_only_on_its_first_report() {
        assertTrue(drafts.report("entry-1", hasDraft = false))
        assertFalse(drafts.report("entry-1", hasDraft = true))
        assertTrue(drafts.hasDraft("entry-1"))
    }

    @Test
    fun settings_or_another_chosen_screen_stays_where_it_is() {
        unfoldOnto(Routes.SETTINGS)

        assertEquals(UnfoldLanding.Stay(StayReason.CHOSEN_SCREEN), handled.single().second)
    }

    @Test
    fun pairing_on_screen_makes_the_landing_wait_for_the_next_screen() {
        assertNull(onScreen(Routes.PAIRING, null, "entry-1", drafts))
        assertEquals(OnScreen.SessionList, onScreen(Routes.SESSIONS, null, "entry-1", drafts))
    }
}
