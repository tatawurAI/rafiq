package ai.tatawur.rafiq.widget

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoverGateTest {
    private val open = CoverAction.Open("weather-app")
    private val steps = mutableListOf<String>()

    private fun act(deviceLocked: Boolean) =
        CoverGate.act(
            open,
            deviceLocked,
            recordTap = { steps += "tap ${it.session}" },
            go = { steps += "go ${it.session}" },
        )

    @Test
    fun a_phone_still_locked_after_the_unlock_callback_records_no_tap_and_does_nothing() {
        assertFalse(act(deviceLocked = true))

        assertEquals(emptyList<String>(), steps)
    }

    @Test
    fun an_unlocked_phone_records_the_tap_before_it_acts() {
        assertTrue(act(deviceLocked = false))

        assertEquals(listOf("tap weather-app", "go weather-app"), steps)
    }
}
