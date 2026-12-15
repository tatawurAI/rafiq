package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

/**
 * The ports the session listens on now, each with Open, or "Open again" when it has a preview already. Nothing
 * takes a preview slot until you tap. Shows nothing while the session has no open port.
 *
 * @param onOpen called with the port you tapped. The state holder decides whether that claims a slot.
 */
@Composable
fun OpenPortsList(
    ports: List<OpenPort>,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (ports.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.ports_title),
            style = MaterialTheme.typography.labelSmall,
            color = RafiqTheme.colors.textMuted,
        )
        ports.forEach { port -> OpenPortRow(port, onOpen) }
    }
}

@Composable
private fun OpenPortRow(
    port: OpenPort,
    onOpen: (Int) -> Unit,
) {
    val spacing = RafiqTheme.spacing
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = spacing.minTouchTarget),
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The label comes from a process name on your server: plain text, nothing more.
        Text(
            text = port.label,
            style = MaterialTheme.typography.bodyMedium,
            color = RafiqTheme.colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(
            onClick = { onOpen(port.port) },
            modifier = Modifier.heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(spacing.hairline, RafiqTheme.colors.borderStrong),
        ) {
            val text = if (port.previewId == null) R.string.port_card_open else R.string.port_open_again
            Text(stringResource(text), color = RafiqTheme.colors.text)
        }
    }
}

/**
 * Asks before closing the preview used least recently, so a port can have its slot. The preview is named by its
 * label, which may belong to another session. Dismissing it closes nothing.
 */
@Composable
fun ClosePreviewDialog(
    prompt: ClosePreviewPrompt,
    onClose: () -> Unit,
    onKeep: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.port_close_title)) },
        text = {
            Text(
                text = stringResource(R.string.port_close_body, prompt.preview.label, prompt.port),
                style = MaterialTheme.typography.bodyMedium,
                color = RafiqTheme.colors.text,
            )
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.port_close_confirm)) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.port_close_keep)) } },
    )
}

@Preview(name = "Open ports", widthDp = 360, heightDp = 200)
@Composable
private fun OpenPortsListPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            OpenPortsList(
                listOf(
                    OpenPort(DEV_PORT, "node on port $DEV_PORT", previewId = "pv-1"),
                    OpenPort(API_PORT, "python3-with-a-long-process-name-that-runs-on and on port $API_PORT"),
                ),
                onOpen = {},
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}

@Preview(name = "Close a preview", widthDp = 360, heightDp = 400)
@Composable
private fun ClosePreviewDialogPreview() {
    RafiqTheme {
        ClosePreviewDialog(
            ClosePreviewPrompt(API_PORT, BusyPreview("pv-2", "s-docs-site", DOCS_PORT, "node on port $DOCS_PORT", 0)),
            onClose = {},
            onKeep = {},
        )
    }
}

private const val DEV_PORT = 5173
private const val API_PORT = 8000
private const val DOCS_PORT = 3000
