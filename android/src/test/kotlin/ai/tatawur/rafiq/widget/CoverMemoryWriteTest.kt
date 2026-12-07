package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.widget.CoverMemoryWrite.FRESH_FOR_MS
import ai.tatawur.rafiq.widget.CoverMemoryWrite.REFRESH_EVERY_MS
import org.junit.jupiter.api.Test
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
    fun the_memory_is_still_fresh_just_before_the_widget_next_redraws() {
        // The newest unwritten render leaves the memory up to one refresh period old, short of a millisecond, and
        // the widget's next redraw comes at most its longer recheck delay later.
        val longestRedrawGapMs = maxOf(Recheck.SOON_MS, Recheck.CALM_MS)
        val oldestMs = REFRESH_EVERY_MS - 1 + longestRedrawGapMs

        assertTrue(
            oldestMs <= FRESH_FOR_MS,
            "the memory can be $oldestMs ms old before the next redraw, past FRESH_FOR_MS of $FRESH_FOR_MS ms",
        )
    }
}
