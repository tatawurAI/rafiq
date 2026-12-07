package ai.tatawur.rafiq.ui.fold

import ai.tatawur.rafiq.ui.fold.UnfoldLanding.Companion.FRESH_FOR_MS
import ai.tatawur.rafiq.widget.CoverShown
import ai.tatawur.rafiq.widget.CoverView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnfoldLandingTest {
    private val closedAtMs = 1_000_000L
    private val coverAtMs = closedAtMs + 30_000
    private val nowMs = coverAtMs + 10_000
    private val glanced = CoverShown("weather-app", coverAtMs, tapped = false)
    private val tapped = glanced.copy(tapped = true)

    private fun decide(
        shown: CoverShown? = glanced,
        onScreen: OnScreen = OnScreen.SessionList,
        now: Long = nowMs,
        awaySinceMs: Long? = closedAtMs,
        coverSeenAtMs: Long? = null,
        openPending: Boolean = false,
    ) = UnfoldLanding.decide(CoverReturn(shown, awaySinceMs, coverSeenAtMs), now, onScreen, openPending)

    @Test
    fun unfolding_from_the_session_list_opens_the_session_the_cover_screen_showed() {
        assertEquals(UnfoldLanding.Open("weather-app"), decide())
    }

    @Test
    fun unfolding_onto_the_same_session_scrolls_it_to_the_latest_event() {
        val landing = decide(onScreen = OnScreen.Session("weather-app", hasDraft = false))

        assertEquals(UnfoldLanding.Latest("weather-app"), landing)
    }

    @Test
    fun a_cover_screen_entry_from_hours_ago_does_not_open_anything() {
        val landing = decide(now = coverAtMs + 3 * 60 * 60 * 1000L)

        assertEquals(UnfoldLanding.Stay(StayReason.STALE), landing)
    }

    @Test
    fun an_unfold_just_inside_the_fresh_window_still_opens_and_just_after_it_does_not() {
        assertEquals(UnfoldLanding.Open("weather-app"), decide(now = coverAtMs + FRESH_FOR_MS))
        assertEquals(UnfoldLanding.Stay(StayReason.STALE), decide(now = coverAtMs + FRESH_FOR_MS + 1))
    }

    @Test
    fun an_entry_dated_after_now_counts_as_stale() {
        assertEquals(UnfoldLanding.Stay(StayReason.STALE), decide(now = coverAtMs - 1))
    }

    @Test
    fun the_same_top_card_seen_on_the_cover_just_now_opens_although_it_first_showed_an_hour_ago() {
        val hourOld = glanced.copy(atMs = closedAtMs - 60 * 60 * 1000L)

        assertEquals(UnfoldLanding.Open("weather-app"), decide(shown = hourOld, coverSeenAtMs = coverAtMs))
    }

    @Test
    fun an_old_entry_with_no_sighting_since_you_left_does_not_open() {
        val hourOld = glanced.copy(atMs = closedAtMs - 60 * 60 * 1000L)

        assertEquals(UnfoldLanding.Stay(StayReason.STALE), decide(shown = hourOld, now = closedAtMs + 1_000))
    }

    @Test
    fun what_the_cover_screen_showed_before_you_last_left_the_app_does_not_open() {
        val landing = decide(awaySinceMs = coverAtMs + 1)

        assertEquals(UnfoldLanding.Stay(StayReason.SHOWN_BEFORE_YOU_LEFT), landing)
    }

    @Test
    fun after_the_process_restarted_a_fresh_entry_still_opens() {
        assertEquals(UnfoldLanding.Open("weather-app"), decide(awaySinceMs = null))
    }

    @Test
    fun a_draft_in_another_session_keeps_you_there_even_after_a_tap_on_the_cover() {
        val landing = decide(shown = tapped, onScreen = OnScreen.Session("docs-site", hasDraft = true))

        assertEquals(UnfoldLanding.Stay(StayReason.DRAFT), landing)
    }

    @Test
    fun a_draft_in_the_same_session_is_not_scrolled_away_from() {
        val landing = decide(onScreen = OnScreen.Session("weather-app", hasDraft = true))

        assertEquals(UnfoldLanding.Stay(StayReason.DRAFT), landing)
    }

    @Test
    fun a_glance_at_the_cover_does_not_pull_you_out_of_another_session() {
        val landing = decide(onScreen = OnScreen.Session("docs-site", hasDraft = false))

        assertEquals(UnfoldLanding.Stay(StayReason.CHOSEN_SCREEN), landing)
    }

    @Test
    fun acting_on_a_card_opens_its_session_over_another_one_without_a_draft() {
        val landing = decide(shown = tapped, onScreen = OnScreen.Session("docs-site", hasDraft = false))

        assertEquals(UnfoldLanding.Open("weather-app"), landing)
    }

    @Test
    fun a_tap_older_than_the_fresh_window_is_only_a_glance_even_with_a_new_sighting() {
        val oldTap = tapped.copy(atMs = coverAtMs - FRESH_FOR_MS - 1)
        val landing =
            decide(
                shown = oldTap,
                onScreen = OnScreen.Session("docs-site", hasDraft = false),
                awaySinceMs = null,
                coverSeenAtMs = coverAtMs,
                now = coverAtMs,
            )

        assertEquals(UnfoldLanding.Stay(StayReason.CHOSEN_SCREEN), landing)
    }

    @Test
    fun a_tap_from_before_you_last_left_the_app_is_only_a_glance() {
        val earlierTap = tapped.copy(atMs = closedAtMs - 1)
        val landing =
            decide(
                shown = earlierTap,
                onScreen = OnScreen.Session("docs-site", hasDraft = false),
                coverSeenAtMs = coverAtMs,
            )

        assertEquals(UnfoldLanding.Stay(StayReason.CHOSEN_SCREEN), landing)
    }

    @Test
    fun settings_or_any_other_screen_you_opened_stays() {
        assertEquals(
            UnfoldLanding.Stay(StayReason.CHOSEN_SCREEN),
            decide(shown = tapped, onScreen = OnScreen.Elsewhere),
        )
    }

    @Test
    fun a_notification_or_card_open_request_wins_over_the_cover_memory() {
        assertEquals(UnfoldLanding.Stay(StayReason.EXPLICIT_OPEN), decide(openPending = true))
    }

    @Test
    fun nothing_shown_on_the_cover_screen_leaves_the_app_as_it_was() {
        assertEquals(UnfoldLanding.Stay(StayReason.NOTHING_SHOWN), decide(shown = null))
    }

    @Test
    fun a_return_not_handled_before_the_app_leaves_again_is_dropped() {
        val returns = CoverReturns()
        returns.left(closedAtMs)
        returns.returned(glanced, coverSeenAtMs = coverAtMs)

        assertEquals(CoverReturn(glanced, closedAtMs, coverAtMs), returns.pending.value)
        returns.left(nowMs)
        assertNull(returns.pending.value)
    }

    @Test
    fun handling_an_older_return_does_not_drop_a_newer_one() {
        val returns = CoverReturns()
        returns.returned(glanced)
        val first = returns.pending.value ?: error("no return")
        returns.left(closedAtMs)
        returns.returned(tapped)

        returns.handled(first)

        assertEquals(CoverReturn(tapped, closedAtMs), returns.pending.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun only_cards_drawn_while_the_main_screen_is_off_count_as_a_sighting() =
        runTest(UnconfinedTestDispatcher()) {
            var mainOff = false
            var clockMs = 100L
            val views = MutableStateFlow<CoverView>(CoverView.Locked(needsYou = false))
            val sightings = CoverSightings({ mainOff }, { clockMs })
            sightings.start(views, backgroundScope)

            views.value = CoverView.Cards(emptyList(), more = 0)
            assertNull(sightings.lastAtMs, "cards drawn while the phone is open")

            mainOff = true
            views.value = CoverView.Locked(needsYou = true)
            assertNull(sightings.lastAtMs, "a locked cover screen shows no session")

            clockMs = 200L
            views.value = CoverView.Cards(emptyList(), more = 1)
            assertEquals(200L, sightings.lastAtMs)
        }
}
