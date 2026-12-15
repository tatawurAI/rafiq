package ai.tatawur.rafiq.sessions

import kotlinx.coroutines.test.runTest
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

    // While a reply streams, every delta asks for the end. Each ask used to restart the settle, with a scroll and a
    // fresh frame loop per delta. One settle now takes them, scrolls only when the bottom moved, and watches longer.
    @Test
    fun asks_during_a_settle_extend_it_without_another_scroll_at_the_bottom() =
        runTest {
            val target = FakeEnd()
            val asksAtMs = setOf(1_000L, 2_000L)
            var nowMs = 0L

            settleAtEnd(
                target,
                newAsk = { nowMs in asksAtMs },
                frame = { (nowMs + FRAME_MS).also { nowMs = it } * NANOS_PER_MS },
            )

            assertEquals(1, target.scrolls, "only the first scroll, since the list stayed at its bottom")
            assertEquals(3_500L, nowMs, "1.5 s after the last ask")
        }

    @Test
    fun a_bottom_that_moves_during_a_settle_is_scrolled_to_again() =
        runTest {
            val target = FakeEnd()
            var nowMs = 0L

            settleAtEnd(
                target,
                newAsk = { false },
                frame = {
                    target.aboveBottom = nowMs == 500L
                    (nowMs + FRAME_MS).also { nowMs = it } * NANOS_PER_MS
                },
            )

            assertEquals(2, target.scrolls)
        }

    private class FakeEnd : EndTarget {
        var scrolls = 0
        override val userScrolling = false
        override var aboveBottom = false

        override suspend fun scrollToEnd() {
            scrolls++
        }
    }

    private companion object {
        const val FRAME_MS = 100L
        const val NANOS_PER_MS = 1_000_000L
    }
}
