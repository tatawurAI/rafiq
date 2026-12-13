package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow

/**
 * Steps that came one after another, as one card. Folded, it is one line: how many steps, the latest, and whether
 * one still runs or failed. Unfolded, each step is a bare row that shows its output when tapped.
 *
 * @param key the group's row key, which keeps it folded or not as steps join it.
 */
@Composable
internal fun StepsCard(
    key: String,
    tools: List<TimelineItem.Tool>,
    onShowChange: ((path: String) -> Unit)?,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    var open by rememberSaveable(key) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(spacing.hairline, colors.border),
    ) {
        Column(modifier = Modifier.animateContentSize()) {
            StepsHeader(stepsSummary(tools), open) { open = !open }
            if (open) {
                tools.forEach { tool ->
                    HorizontalDivider(color = colors.border, thickness = spacing.hairline)
                    var expanded by rememberSaveable(tool.key) { mutableStateOf(false) }
                    ToolCard(
                        tool = tool,
                        expanded = expanded,
                        onToggle = { expanded = !expanded },
                        answering = false,
                        onAnswer = {},
                        onShowChange = onShowChange,
                        grouped = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepsHeader(
    summary: StepsSummary,
    open: Boolean,
    onToggle: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val stateLabel = stringResource(if (open) R.string.tool_steps_collapse else R.string.tool_steps_expand)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = spacing.minTouchTarget)
                .clickable(role = Role.Button, onClickLabel = stateLabel, onClick = onToggle)
                .padding(horizontal = spacing.smallMedium, vertical = spacing.small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        Text(
            text = pluralStringResource(R.plurals.tool_steps, summary.count, summary.count),
            style = MaterialTheme.typography.labelLarge,
            color = colors.text,
        )
        Text(
            text = summary.latest.inputSummary,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = plexMono),
            color = colors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        when {
            summary.failed > 0 -> {
                Text(
                    pluralStringResource(R.plurals.tool_steps_failed, summary.failed, summary.failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.deletion,
                )
            }

            summary.running -> {
                Text(
                    stringResource(R.string.tool_in_progress),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.accent,
                )
            }
        }
        Icon(
            painter = painterResource(if (open) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
            contentDescription = null,
            modifier = Modifier.size(spacing.icon),
            tint = colors.textMuted,
        )
    }
}
