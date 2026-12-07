package ai.tatawur.rafiq.ui.fold

import ai.tatawur.rafiq.ui.fold.UnfoldLanding.Companion.FRESH_FOR_MS
import ai.tatawur.rafiq.widget.CoverShown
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
        openPending: Boolean = false,
        explicitOpen: Boolean = false,
    ) = UnfoldLanding.decide(CoverReturn(shown, awaySinceMs, explicitOpen), now, onScreen, openPending)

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
    fun a_tap_from_before_you_last_left_the_app_opens_nothing() {
        val earlierTap = tapped.copy(atMs = closedAtMs - 1)
        val landing =
            decide(
                shown = earlierTap,
                onScreen = OnScreen.Session("docs-site", hasDraft = false),
            )

        assertEquals(UnfoldLanding.Stay(StayReason.SHOWN_BEFORE_YOU_LEFT), landing)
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
        returns.returned(glanced)

        assertEquals(CoverReturn(glanced, closedAtMs), returns.pending.value)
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

    @Test
    fun an_open_request_handled_before_the_cover_memory_was_read_still_wins_over_a_fresh_tap() {
        val returns = CoverReturns()
        returns.left(closedAtMs)
        // The notification's request is opened and consumed, then the slow cover read arrives.
        returns.explicitOpen()
        returns.returned(tapped)
        val back = returns.pending.value ?: error("no return")

        val landing = UnfoldLanding.decide(back, nowMs, OnScreen.Session("docs-site", false), openPending = false)

        assertEquals(UnfoldLanding.Stay(StayReason.EXPLICIT_OPEN), landing)
    }

    @Test
    fun an_open_request_after_the_cover_read_marks_the_waiting_return() {
        val returns = CoverReturns()
        returns.returned(tapped)
        returns.explicitOpen()

        assertEquals(true, returns.pending.value?.explicitOpen)
    }

    @Test
    fun leaving_the_main_screen_ends_an_open_request() {
        val returns = CoverReturns()
        returns.explicitOpen()
        returns.left(closedAtMs)
        returns.returned(tapped)

        assertEquals(false, returns.pending.value?.explicitOpen)
    }

    @Test
    fun a_new_process_takes_the_leaving_time_from_disk_so_an_entry_from_before_you_left_stays() {
        val afterProcessDeath = CoverReturns()
        afterProcessDeath.returned(glanced, storedLeftAtMs = coverAtMs + 1)
        val back = afterProcessDeath.pending.value ?: error("no return")

        assertEquals(coverAtMs + 1, back.awaySinceMs)
        assertEquals(
            UnfoldLanding.Stay(StayReason.SHOWN_BEFORE_YOU_LEFT),
            UnfoldLanding.decide(back, nowMs, OnScreen.SessionList, openPending = false),
        )
    }

    @Test
    fun the_leaving_time_this_process_saw_wins_over_the_one_on_disk() {
        val returns = CoverReturns()
        returns.left(closedAtMs)
        returns.returned(glanced, storedLeftAtMs = closedAtMs - 5_000)

        assertEquals(closedAtMs, returns.pending.value?.awaySinceMs)
    }

    @Test
    fun every_decision_about_a_remembered_session_forgets_it_except_when_nothing_was_shown() {
        val back = CoverReturn(glanced, closedAtMs)

        assertEquals("weather-app", UnfoldLanding.Open("weather-app").forgets(back))
        assertEquals("weather-app", UnfoldLanding.Latest("weather-app").forgets(back))
        StayReason.entries.filter { it != StayReason.NOTHING_SHOWN }.forEach { reason ->
            assertEquals("weather-app", UnfoldLanding.Stay(reason).forgets(back), "$reason")
        }
        assertNull(UnfoldLanding.Stay(StayReason.NOTHING_SHOWN).forgets(CoverReturn(null, closedAtMs)))
    }

    @Test
    fun a_recreated_activity_neither_reopens_its_first_intent_nor_blocks_the_next_unfold() {
        val returns = CoverReturns()
        val opened = mutableListOf<String>()
        returns.left(closedAtMs)
        // After process death Android starts the activity again with the old notification's intent.
        returns.openRequested("docs-site", newRequest = false, open = opened::add)
        returns.returned(glanced)
        val back = returns.pending.value ?: error("no return")

        assertEquals(emptyList<String>(), opened)
        assertEquals(
            UnfoldLanding.Open("weather-app"),
            UnfoldLanding.decide(back, nowMs, OnScreen.SessionList, openPending = false),
        )
    }

    @Test
    fun a_new_open_request_opens_its_session_and_wins_over_a_cover_read_that_arrives_after_it() {
        val returns = CoverReturns()
        val opened = mutableListOf<String>()
        returns.left(closedAtMs)
        // A notification tap: the navigation may open and consume it before the slow cover read arrives.
        returns.openRequested("docs-site", newRequest = true, open = opened::add)
        returns.returned(tapped)
        val back = returns.pending.value ?: error("no return")

        assertEquals(listOf("docs-site"), opened)
        assertEquals(
            UnfoldLanding.Stay(StayReason.EXPLICIT_OPEN),
            UnfoldLanding.decide(back, nowMs, OnScreen.Session("docs-site", false), openPending = false),
        )
    }

    @Test
    fun an_intent_that_names_no_session_is_no_open_request() {
        val returns = CoverReturns()
        returns.openRequested(null, newRequest = true) { error("opened $it") }
        returns.returned(glanced)

        assertEquals(false, returns.pending.value?.explicitOpen)
    }
}
