package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.widget.CoverMemoryWrite.FRESH_FOR_MS
import ai.tatawur.rafiq.widget.CoverMemoryWrite.REFRESH_EVERY_MS
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoverMemoryWriteTest {
    private val shown = CoverShown("weather-app", 1_000_000L, tapped = false)

    private fun write(
        next: CoverShown?,
        tap: Boolean = false,
    ) = CoverMemoryWrite.shouldWrite(shown, next, tap)

    @Test
    fun a_render_that_only_moves_the_time_is_written_once_a_refresh_period_has_passed() {
        assertFalse(write(shown.copy(atMs = shown.atMs + REFRESH_EVERY_MS - 1)))
        assertTrue(write(shown.copy(atMs = shown.atMs + REFRESH_EVERY_MS)))
    }

    @Test
    fun a_new_session_or_tapped_flag_is_written_at_once() {
        assertTrue(write(CoverShown("docs-site", shown.atMs + 1, tapped = false)))
        assertTrue(write(shown.copy(atMs = shown.atMs + 1, tapped = true)))
    }

    @Test
    fun a_tap_is_always_written() {
        assertTrue(write(shown.copy(atMs = shown.atMs + 1), tap = true))
    }

    @Test
    fun the_same_value_is_never_written() {
        assertFalse(write(shown, tap = true))
    }

    @Test
    fun a_time_that_went_back_is_written_so_the_memory_follows_the_clock() {
        assertTrue(write(shown.copy(atMs = shown.atMs - 1)))
    }

    @Test
    fun a_card_kept_on_the_cover_for_ten_minutes_stays_fresh_with_a_write_on_each_calm_redraw() {
        val session =
            Session("weather-app", "claude-code", "/srv/weather-app", "weather-app", AgentState.WAITING_ON_YOU, 0, 1)
        val view = CoverModel.of(listOf(SessionListItem(session, null, emptyList())), locked = false, paired = true)
        var drawn: CoverView = CoverView.Locked(needsYou = true)
        var stored: CoverShown? = null
        var writes = 0
        var nowMs = 0L
        var fromRecheck = false
        while (nowMs <= 10 * 60_000L) {
            val next = CoverShown.afterRender(stored, view, nowMs)
            if (CoverMemoryWrite.shouldWrite(stored, next, tap = false)) {
                stored = next
                writes++
            }
            // The widget's own schedule: soon after the cards appear, then calm while they stay the same.
            val recheck = Recheck.after(drawn, view, fromRecheck) as Recheck.Arm
            drawn = view
            val ageAtNextRedrawMs = nowMs + recheck.delayMs - (stored?.atMs ?: 0)
            // An unfold a full redraw from now must still find the memory fresh.
            assertTrue(ageAtNextRedrawMs <= FRESH_FOR_MS, "at $nowMs the memory would be $ageAtNextRedrawMs ms old")
            nowMs += recheck.delayMs
            fromRecheck = true
        }

        // The first render, then one per calm redraw after the quick one at 20 s.
        val calmRedraws = (10 * 60_000L - Recheck.SOON_MS) / Recheck.CALM_MS
        assertEquals(1 + calmRedraws, writes.toLong())
    }
}
