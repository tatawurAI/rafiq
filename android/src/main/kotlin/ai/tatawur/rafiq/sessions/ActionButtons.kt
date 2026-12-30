package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.ui.theme.RafiqColors
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// An outlined or text button that sets its own label colour and border keeps them when it is off, and so looks as
// if it still works. These give the colour for its state, faded as Material fades the buttons it colours itself.

/** How much of a colour shows on a button that is off, as Material's own disabled content. */
internal const val OFF_ALPHA = 0.38f

/** [base] for a control that is [enabled], or faded for one that is off. */
internal fun forState(
    base: Color,
    enabled: Boolean,
): Color = if (enabled) base else base.copy(alpha = base.alpha * OFF_ALPHA)

/** The label colour of a secondary action button, faded when it is off. */
internal fun RafiqColors.actionLabel(enabled: Boolean): Color = forState(text, enabled)

/** The hairline border of a secondary action button, faded when it is off. */
@Composable
internal fun actionBorder(
    enabled: Boolean,
    color: Color = RafiqTheme.colors.borderStrong,
): BorderStroke = BorderStroke(RafiqTheme.spacing.hairline, forState(color, enabled))
