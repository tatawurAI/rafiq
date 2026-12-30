package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.ui.theme.darkRafiqColors
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A secondary button that sets its own label colour keeps it when it is off unless it asks for the faded one, as the
 * Deny and Open buttons did while the chat was catching up (ADR 0025): they were off but looked as if they worked.
 */
class ActionButtonsTest {
    private val colors = darkRafiqColors

    @Test
    fun a_button_that_is_off_has_a_label_faded_as_far_as_materials_own() {
        val on = colors.actionLabel(enabled = true)
        val off = colors.actionLabel(enabled = false)

        assertEquals(colors.text, on)
        assertEquals(on.copy(alpha = on.alpha * OFF_ALPHA), off)
        assertTrue(off.alpha < on.alpha / 2, "visibly fainter")
    }

    @Test
    fun a_faded_colour_keeps_its_hue() {
        val off = forState(colors.textMuted, enabled = false)

        assertEquals(colors.textMuted.copy(alpha = 1f), off.copy(alpha = 1f))
    }
}
