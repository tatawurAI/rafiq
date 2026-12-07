package ai.tatawur.rafiq.ui.fold

import androidx.window.layout.FoldingFeature.Orientation
import androidx.window.layout.FoldingFeature.State
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FoldPostureTest {
    // Z Flip main screen: 1080 px wide, the fold reported as a line at mid-height.
    @Test
    fun a_half_opened_horizontal_fold_across_the_window_splits_at_its_bounds() {
        val hinge = flexHinge(State.HALF_OPENED, Orientation.HORIZONTAL, 1260, 1260, 1080, windowWidthPx = 1080)

        assertEquals(Hinge(topPx = 1260, bottomPx = 1260), hinge)
    }

    @Test
    fun a_flat_phone_keeps_one_column() {
        assertNull(flexHinge(State.FLAT, Orientation.HORIZONTAL, 1260, 1260, 1080, windowWidthPx = 1080))
    }

    @Test
    fun a_vertical_fold_keeps_one_column() {
        // As wide as the window, so only the orientation rules it out.
        assertNull(flexHinge(State.HALF_OPENED, Orientation.VERTICAL, 0, 2520, 1080, windowWidthPx = 1080))
    }

    @Test
    fun a_fold_that_crosses_only_part_of_the_window_keeps_one_column() {
        assertNull(flexHinge(State.HALF_OPENED, Orientation.HORIZONTAL, 1260, 1260, 540, windowWidthPx = 1080))
    }
}
