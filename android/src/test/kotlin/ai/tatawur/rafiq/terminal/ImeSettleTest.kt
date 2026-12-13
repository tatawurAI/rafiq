package ai.tatawur.rafiq.terminal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ImeSettleTest {
    // Seen on the phone: switching to Terminal with the keyboard up, the keyboard flickered between shown and hidden
    // and each report toggled the terminal's request, which made it flicker again.
    @Test
    fun a_keyboard_that_flickers_while_it_hands_over_is_not_taken_as_closed() =
        runTest {
            val ime = MutableStateFlow(true)
            var hides = 0
            backgroundScope.launch { ime.settledHides(IME_SETTLE).collect { hides++ } }
            runCurrent()

            repeat(10) {
                ime.value = false
                advanceTimeBy(50)
                ime.value = true
                advanceTimeBy(50)
            }
            runCurrent()

            assertEquals(0, hides)
        }

    @Test
    fun a_keyboard_you_closed_is_taken_as_closed_once() =
        runTest {
            val ime = MutableStateFlow(true)
            var hides = 0
            backgroundScope.launch { ime.settledHides(IME_SETTLE).collect { hides++ } }
            runCurrent()

            ime.value = false
            advanceTimeBy(IME_SETTLE.inWholeMilliseconds + 1)
            runCurrent()

            assertEquals(1, hides)
        }
}
