package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.MutatorMutex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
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

    // Seen on the phone: you scrolled up while a reply streamed, and after that "Jump to latest" did nothing. A
    // scroll to the end that started under your drag threw, and the throw ended every later scroll to the end.
    @Test
    fun a_scroll_that_your_own_scroll_beats_ends_the_settle_without_throwing() =
        runTest(UnconfinedTestDispatcher()) {
            val list = MutatorMutex()
            backgroundScope.launch { list.mutate(MutatePriority.UserInput) { awaitCancellation() } }
            val target = FakeEnd(list)
            var frames = 0

            settleAtEnd(target, newAsk = { false }, frame = { (++frames * FRAME_MS) * NANOS_PER_MS })

            assertEquals(0, target.scrolls)
            assertEquals(0, frames, "it ends at once")
        }

    // Chat leaving the screen cancels a settle mid-scroll. It must end there, not carry on as if your scroll had beaten
    // it: the caller would take the next ask and scroll a list that is gone.
    @Test
    fun a_settle_cancelled_mid_scroll_is_cancelled_not_beaten() =
        runTest(UnconfinedTestDispatcher()) {
            var carriedOn = false
            val settle =
                launch {
                    settleAtEnd(FakeEnd(during = { awaitCancellation() }), newAsk = { false }, frame = { 0L })
                    carriedOn = true
                }

            settle.cancel()
            settle.join()

            assertFalse(carriedOn)
        }

    /** A list end that moves through [list] the way the real list does, so a scroll gives way to one held by you. */
    private class FakeEnd(
        private val list: MutatorMutex = MutatorMutex(),
        private val during: suspend () -> Unit = {},
    ) : EndTarget {
        var scrolls = 0
        override val userScrolling = false
        override var aboveBottom = false

        override suspend fun scrollToEnd() {
            list.mutate {
                scrolls++
                during()
            }
        }
    }

    private companion object {
        const val FRAME_MS = 100L
        const val NANOS_PER_MS = 1_000_000L
    }
}
