package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

/**
 * The Previews sheet, from the session menu: an address field that opens a port of this session at any path, and
 * the ports the session listens on now, each with Open, or "Open again" when it has a preview already. Nothing
 * takes a preview slot until you open something. The cover screen never shows it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreviewsSheet(
    sheet: PreviewsSheetState,
    ports: List<OpenPort>,
    actions: PreviewsSheetActions,
) {
    ModalBottomSheet(
        onDismissRequest = actions.onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = RafiqTheme.colors.surface,
    ) {
        PreviewsSheetContent(sheet, ports, actions)
    }
}

/** The sheet's body without the sheet around it, so a preview can show it. */
@Composable
internal fun PreviewsSheetContent(
    sheet: PreviewsSheetState,
    ports: List<OpenPort>,
    actions: PreviewsSheetActions,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = spacing.medium, end = spacing.medium, bottom = spacing.large),
        verticalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        Text(
            text = stringResource(R.string.previews_title),
            style = MaterialTheme.typography.titleMedium,
            color = RafiqTheme.colors.text,
        )
        AddressField(sheet, actions)
        Text(
            text = stringResource(R.string.ports_title),
            style = MaterialTheme.typography.labelSmall,
            color = RafiqTheme.colors.textMuted,
            modifier = Modifier.padding(top = spacing.small),
        )
        if (ports.isEmpty()) {
            Text(
                text = stringResource(R.string.previews_none),
                style = MaterialTheme.typography.bodyMedium,
                color = RafiqTheme.colors.textMuted,
            )
        }
        ports.forEach { port -> OpenPortRow(port, actions.onOpen) }
    }
}

/** The address field and Go. What the last Go said shows under the field, until you type again. */
@Composable
private fun AddressField(
    sheet: PreviewsSheetState,
    actions: PreviewsSheetActions,
) {
    val spacing = RafiqTheme.spacing
    val canGo = sheet.address.isNotBlank()
    // A port or a sign-in it names would ask your server to act while the chat may be behind it (ADR 0025).
    val catchingUp = LocalCatchingUp.current
    val problem = sheet.problem
    Row(
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
        verticalAlignment = Alignment.Top,
    ) {
        OutlinedTextField(
            value = sheet.address,
            onValueChange = actions.onEdit,
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.previews_address)) },
            placeholder = { Text(stringResource(R.string.previews_address_hint)) },
            supportingText = {
                Text(if (problem == null) stringResource(R.string.previews_address_help) else problemText(problem))
            },
            isError = problem != null,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = plexMono),
            singleLine = true,
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
            keyboardActions = KeyboardActions(onGo = { if (canGo && !catchingUp) actions.onGo() }),
            colors = newSessionFieldColors(),
        )
        Button(
            onClick = actions.onGo,
            enabled = canGo && !catchingUp,
            // Level with the field's outline, which sits below the room its floating label takes.
            modifier = Modifier.padding(top = spacing.small).heightIn(min = spacing.largeTouchTarget),
            shape = MaterialTheme.shapes.small,
        ) {
            Text(stringResource(R.string.previews_go))
        }
    }
}

@Composable
private fun problemText(problem: AddressProblem): String =
    when (problem) {
        is AddressProblem.NotListening -> stringResource(R.string.previews_not_listening, problem.port)
        is AddressProblem.Refused -> stringResource(refusalText(problem.reason))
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
        // The label comes from your server, which names the port in it: plain text, nothing more.
        Text(
            text = port.label,
            style = MaterialTheme.typography.bodyMedium,
            color = RafiqTheme.colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // The port may have closed since the chat on screen (ADR 0025).
        val enabled = !LocalCatchingUp.current
        OutlinedButton(
            onClick = { onOpen(port.port) },
            enabled = enabled,
            modifier = Modifier.heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
            border = actionBorder(enabled),
        ) {
            val text = if (port.previewId == null) R.string.port_card_open else R.string.port_open_again
            Text(stringResource(text), color = RafiqTheme.colors.actionLabel(enabled))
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
        confirmButton = {
            // Closing a preview asks your server to act, so it waits while the chat catches up (ADR 0025).
            TextButton(onClick = onClose, enabled = !LocalCatchingUp.current) {
                Text(stringResource(R.string.port_close_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.port_close_keep)) } },
    )
}

private val previewPorts =
    listOf(
        OpenPort(DEV_PORT, "node - weather-app - $DEV_PORT", previewId = "pv-1"),
        OpenPort(API_PORT, "python3-with-a-long-name - forecast-service-wi.. - $API_PORT"),
    )

@Preview(name = "Previews sheet", widthDp = 360, heightDp = 360)
@Composable
private fun PreviewsSheetPreview() {
    RafiqTheme {
        Surface(color = RafiqTheme.colors.surface) {
            PreviewsSheetContent(PreviewsSheetState(), previewPorts, PreviewsSheetActions())
        }
    }
}

@Preview(name = "Previews sheet, port not listening", widthDp = 360, heightDp = 360)
@Composable
private fun PreviewsSheetNotListeningPreview() {
    RafiqTheme {
        Surface(color = RafiqTheme.colors.surface) {
            PreviewsSheetContent(
                PreviewsSheetState("localhost:3000/settings", AddressProblem.NotListening(DOCS_PORT)),
                previewPorts,
                PreviewsSheetActions(),
            )
        }
    }
}

@Preview(name = "Previews sheet, refused, no ports", widthDp = 360, heightDp = 300)
@Composable
private fun PreviewsSheetRefusedPreview() {
    RafiqTheme {
        Surface(color = RafiqTheme.colors.surface) {
            PreviewsSheetContent(
                PreviewsSheetState("nas.local:5000", AddressProblem.Refused(LinkRefusal.PRIVATE_NETWORK)),
                emptyList(),
                PreviewsSheetActions(),
            )
        }
    }
}

@Preview(name = "Close a preview", widthDp = 360, heightDp = 400)
@Composable
private fun ClosePreviewDialogPreview() {
    RafiqTheme {
        ClosePreviewDialog(
            ClosePreviewPrompt(
                API_PORT,
                BusyPreview("pv-2", "s-docs-site", DOCS_PORT, "node - docs-site - $DOCS_PORT", 0),
            ),
            onClose = {},
            onKeep = {},
        )
    }
}

private const val DEV_PORT = 5173
private const val API_PORT = 8000
private const val DOCS_PORT = 3000
