package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

// The open-port cards of ADR 0017. Nothing takes a preview slot until you tap Open.

/**
 * A port the session started listening on, as a compact card in the timeline. The label comes from a process name,
 * so it is shown as plain text and nothing else. Open asks your server for a preview of the port.
 *
 * @param onOpen called with the item's port when you tap Open.
 */
@Composable
fun PortOpenedCard(
    item: TimelineItem.PortOpened,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = RafiqTheme.colors.surface,
        border = BorderStroke(spacing.hairline, RafiqTheme.colors.border),
    ) {
        Row(
            modifier = Modifier.padding(spacing.smallMedium),
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.port_card_title, item.label),
                style = MaterialTheme.typography.bodyMedium,
                color = RafiqTheme.colors.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // The port may have closed since the chat on screen (ADR 0025).
            val enabled = !LocalCatchingUp.current
            OutlinedButton(
                onClick = { onOpen(item.port) },
                enabled = enabled,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = MaterialTheme.shapes.small,
                border = actionBorder(enabled),
            ) { Text(stringResource(R.string.port_card_open), color = RafiqTheme.colors.actionLabel(enabled)) }
        }
    }
}

@Preview(name = "Open-port cards", widthDp = 360, heightDp = 320)
@Composable
private fun PortCardsPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
                verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.smallMedium),
            ) {
                PortOpenedCard(TimelineItem.PortOpened("port:1:5173", 1, DEV_PORT, "node on port 5173"), onOpen = {})
                PortOpenedCard(
                    TimelineItem.PortOpened(
                        "port:2:8000",
                        2,
                        OTHER_DEV_PORT,
                        "python3-with-a-long-process-name on port 8000",
                    ),
                    onOpen = {},
                )
            }
        }
    }
}

private const val DEV_PORT = 5173
private const val OTHER_DEV_PORT = 8000
