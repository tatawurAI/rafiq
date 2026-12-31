package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.ui.theme.RafiqColors
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// An outlined or text button that sets its own label colour and border keeps them when it is off, and so looks as
// if it still works. These give the colour for its state, faded as Material fades the buttons it colours itself:
// the label to 0.38, the outline to 0.12.

/** How much of a label shows on a control that is off, as Material's own disabled content. */
internal const val OFF_ALPHA = 0.38f

/** How much of an outline shows on a control that is off, as Material's own disabled outline. */
internal const val OFF_BORDER_ALPHA = 0.12f

/** [base] for a control that is [enabled], or faded by [offAlpha] for one that is off. */
internal fun forState(
    base: Color,
    enabled: Boolean,
    offAlpha: Float = OFF_ALPHA,
): Color = if (enabled) base else base.copy(alpha = base.alpha * offAlpha)

/** The label colour of a secondary action button, faded when it is off. */
internal fun RafiqColors.actionLabel(enabled: Boolean): Color = forState(text, enabled)

/** The hairline border of a secondary action button, faded when it is off. */
@Composable
internal fun actionBorder(
    enabled: Boolean,
    color: Color = RafiqTheme.colors.borderStrong,
): BorderStroke = BorderStroke(RafiqTheme.spacing.hairline, actionBorderColor(color, enabled))

/** The colour of a secondary action button's outline, faded when it is off. */
internal fun actionBorderColor(
    color: Color,
    enabled: Boolean,
): Color = forState(color, enabled, OFF_BORDER_ALPHA)
