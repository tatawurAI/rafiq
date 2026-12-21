package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ListUpdatedTest {
    private val atMs = 1_000_000_000L

    private fun after(ms: Long) = ListUpdated.of(atMs, atMs + ms)

    @Test
    fun the_age_reads_as_just_now_then_whole_seconds_minutes_hours_and_days() {
        assertEquals(ListUpdated.JustNow, after(9_999))
        assertEquals(ListUpdated.SecondsAgo(10), after(10_000))
        assertEquals(ListUpdated.SecondsAgo(59), after(59_999))
        assertEquals(ListUpdated.MinutesAgo(1), after(60_000))
        assertEquals(ListUpdated.MinutesAgo(59), after(3_599_999))
        assertEquals(ListUpdated.HoursAgo(1), after(3_600_000))
        assertEquals(ListUpdated.DaysAgo(2), after(2 * 86_400_000L))
    }

    @Test
    fun a_clock_set_back_after_the_list_arrived_reads_as_just_now() {
        assertEquals(ListUpdated.JustNow, after(-60_000))
    }
}
