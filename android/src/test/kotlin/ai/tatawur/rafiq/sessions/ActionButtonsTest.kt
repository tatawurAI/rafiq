package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.ui.theme.darkRafiqColors
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The faded colours of a secondary button that is off (ADR 0025). Whether each button asks for them is checked on
 * the emulator only: the repo has no Compose UI tests. The app has one palette, the dark one.
 */
class ActionButtonsTest {
    private val colors = darkRafiqColors

    @Test
    fun a_button_that_is_off_has_its_label_and_outline_faded_as_far_as_materials_own() {
        val on = colors.actionLabel(enabled = true)
        val off = colors.actionLabel(enabled = false)

        assertEquals(colors.text, on)
        // A colour keeps its alpha in eight bits.
        assertEquals(on.alpha * MATERIAL_OFF_LABEL, off.alpha, absoluteTolerance = ALPHA_STEP)
        assertTrue(off.alpha < on.alpha / 2, "visibly fainter")
        assertEquals(
            colors.borderStrong.alpha * MATERIAL_OFF_OUTLINE,
            actionBorderColor(colors.borderStrong, enabled = false).alpha,
            absoluteTolerance = ALPHA_STEP,
        )
    }

    private companion object {
        const val ALPHA_STEP = 1f / 255

        // Material 3's own disabled alphas, for content and for an outline.
        const val MATERIAL_OFF_LABEL = 0.38f
        const val MATERIAL_OFF_OUTLINE = 0.12f
    }
}
