package ai.tatawur.rafiq.ui.components

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SecureHoldsTest {
    // Terminal and the sign-in page can overlap, for example while one screen's exit and the next one's entry
    // share a frame. The first to leave must not lift the flag from the one still showing.
    @Test
    fun the_flag_goes_on_with_the_first_holder_and_off_only_with_the_last() {
        val holds = SecureHolds()

        assertEquals(listOf(true, false), listOf(holds.acquire(), holds.acquire()))
        assertEquals(listOf(false, true), listOf(holds.release(), holds.release()))
    }

    @Test
    fun an_extra_release_does_not_go_below_zero() {
        val holds = SecureHolds()

        assertEquals(false, holds.release())
        assertEquals(true, holds.acquire())
        assertEquals(true, holds.release())
    }
}
