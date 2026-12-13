package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class EndSettleTest {
    // Seen on the phone: "Jump to latest" stopped short when an image above the last message loaded after the jump.
    @Test
    fun a_bottom_that_moves_after_the_jump_is_followed() {
        assertEquals(EndSettle.SCROLL, EndSettle.next(userScrolling = false, aboveBottom = true))
    }

    @Test
    fun your_own_scroll_ends_it_even_above_the_bottom() {
        assertEquals(EndSettle.DONE, EndSettle.next(userScrolling = true, aboveBottom = true))
    }

    @Test
    fun at_the_bottom_it_keeps_watching() {
        assertEquals(EndSettle.KEEP, EndSettle.next(userScrolling = false, aboveBottom = false))
    }
}
