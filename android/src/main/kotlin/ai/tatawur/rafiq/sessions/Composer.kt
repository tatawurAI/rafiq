package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.components.horizontalFadingEdges
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

/**
 * What the composer's mic button needs to know and do.
 *
 * @property listening true while the recogniser hears you.
 * @property onToggle starts listening, asking for the microphone first if needed, or stops.
 */
@Immutable
data class DictationControl(
    val listening: Boolean,
    val onToggle: () -> Unit,
)

/** A quick-reply chip: what it does and what it says. */
@Immutable
data class QuickReplyChip(
    val reply: QuickReply,
    val label: String,
)

/** The quick replies M2 ships with. Editing them comes later. */
@Composable
fun defaultQuickReplies(): List<QuickReplyChip> {
    val yes = stringResource(R.string.quick_reply_yes)
    val explain = stringResource(R.string.quick_reply_explain)
    val tests = stringResource(R.string.quick_reply_tests)
    return listOf(
        QuickReplyChip(QuickReply.Prompt(yes), yes),
        QuickReplyChip(QuickReply.Prompt(explain), explain),
        QuickReplyChip(QuickReply.Prompt(tests), tests),
        QuickReplyChip(QuickReply.Stop, stringResource(R.string.quick_reply_stop)),
    )
}

/**
 * What the composer shows.
 *
 * @property target what the hint calls the session, for example its title.
 * @property canPrompt false while the main thread works. You can still type.
 * @property canStop true while there is a turn for "Stop" to stop.
 * @property draftVersion changes each time [draft] changed from outside the field, such as dictation or a send
 *   clearing it. Only then does the field take [draft], so what you type is never replaced by an older copy of it.
 * @property attachment the image that goes with the next message, or null.
 * @property preparingImage true while an image you pasted or picked is being read.
 */
@Immutable
data class ComposerState(
    val draft: String,
    val target: String,
    val canPrompt: Boolean,
    val canSend: Boolean,
    val canStop: Boolean,
    val draftVersion: Int = 0,
    val attachment: PreparedImage? = null,
    val preparingImage: Boolean = false,
)

/**
 * The composer's image controls.
 *
 * @property onPick opens the photo picker, which needs no storage permission.
 * @property onPasted takes the content URI of an image pasted into the field, from the clipboard or the keyboard.
 * @property onRemove takes the attached image off the next message.
 */
@Immutable
data class ImageControl(
    val onPick: () -> Unit,
    val onPasted: (uri: String) -> Unit,
    val onRemove: () -> Unit,
)

/**
 * Quick-reply chips over a text field and one round button: the mic while the field is empty, send once there is
 * something to send. The image button sits inside the field.
 *
 * You can type while the agent works, but send and the prompt chips wait for `canPrompt`. "Stop"
 * is the opposite: it is enabled only while there is a turn to stop.
 *
 * @param dictation the mic, or null to hide it when the phone has no on-device recognition.
 * @param showQuickReplies false while an approval waits, where "Yes, go ahead" would read as an
 *   answer to it, and while the keyboard is up.
 * @param images attach and paste an image, or null where the composer takes text only.
 */
@Composable
fun Composer(
    state: ComposerState,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    quickReplies: List<QuickReplyChip>,
    onQuickReply: (QuickReply) -> Unit,
    dictation: DictationControl?,
    modifier: Modifier = Modifier,
    showQuickReplies: Boolean = true,
    images: ImageControl? = null,
) {
    val spacing = RafiqTheme.spacing
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing.small)) {
        if (showQuickReplies) QuickReplyRow(quickReplies, state.canPrompt, state.canStop, onQuickReply)
        if (state.attachment != null || state.preparingImage) {
            AttachmentRow(state.attachment, state.preparingImage, images?.onRemove ?: {})
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(spacing.small)) {
            val hint =
                if (state.canPrompt) {
                    stringResource(R.string.composer_hint, state.target)
                } else {
                    stringResource(R.string.composer_hint_busy)
                }
            DraftField(
                state.draft,
                state.draftVersion,
                hint,
                onDraftChange,
                images,
                Modifier.weight(1f),
            )
            when (composerAction(state.draft, state.canSend, dictation?.listening)) {
                ComposerAction.DICTATE -> MicButton(checkNotNull(dictation))
                ComposerAction.SEND -> SendButton(state.canSend, onSend)
            }
        }
    }
}

@Composable
private fun QuickReplyRow(
    quickReplies: List<QuickReplyChip>,
    canPrompt: Boolean,
    canStop: Boolean,
    onQuickReply: (QuickReply) -> Unit,
) {
    val colors = RafiqTheme.colors
    val scroll = rememberScrollState()
    Row(
        modifier = Modifier.fillMaxWidth().horizontalFadingEdges(scroll).horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        quickReplies.forEach { chip ->
            AssistChip(
                onClick = { onQuickReply(chip.reply) },
                label = { Text(chip.label, maxLines = 1) },
                enabled = if (chip.reply is QuickReply.Stop) canStop else canPrompt,
                shape = RafiqTheme.shapes.pill,
                colors =
                    AssistChipDefaults.assistChipColors(
                        labelColor = colors.textSecondary,
                        disabledLabelColor = colors.textMuted.copy(alpha = DISABLED_ALPHA),
                    ),
                border = AssistChipDefaults.assistChipBorder(enabled = true, borderColor = colors.borderStrong),
            )
        }
    }
}

/**
 * The text field. It keeps its own text while you type and tells [onDraftChange] about each change. It takes [draft]
 * only when [draftVersion] changes. With [onImagePasted], an image pasted from the clipboard or sent by the keyboard
 * becomes the attachment, the first one when there are several, and any text in the same paste goes into the field.
 */
@Composable
private fun DraftField(
    draft: String,
    draftVersion: Int,
    hint: String,
    onDraftChange: (String) -> Unit,
    images: ImageControl?,
    modifier: Modifier = Modifier,
) {
    val onImagePasted = images?.onPasted
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val field = rememberTextFieldState(draft)
    val latestDraft by rememberUpdatedState(draft)
    val latestOnChange by rememberUpdatedState(onDraftChange)
    LaunchedEffect(draftVersion) {
        if (field.text.toString() != latestDraft) field.setTextAndPlaceCursorAtEnd(latestDraft)
    }
    LaunchedEffect(field) {
        snapshotFlow { field.text.toString() }.collect { text -> if (text != latestDraft) latestOnChange(text) }
    }
    val receiver = onImagePasted?.let { Modifier.imagePaste(it) } ?: Modifier
    BasicTextField(
        state = field,
        modifier = modifier.then(receiver).semantics { contentDescription = hint },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.text),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = MAX_LINES),
        decorator = { inner ->
            Box(
                modifier =
                    Modifier
                        .heightIn(min = spacing.composerHeight)
                        .border(spacing.hairline, colors.borderStrong, RafiqTheme.shapes.composerField)
                        .padding(
                            start = if (images != null) spacing.hairline else spacing.medium,
                            end = spacing.medium,
                        ),
                contentAlignment = Alignment.BottomStart,
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    if (images != null) AttachButton(images.onPick)
                    Box(
                        modifier = Modifier.weight(1f).padding(vertical = spacing.smallMedium),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (field.text.isEmpty()) {
                            Text(
                                hint,
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                }
            }
        },
    )
}

/** The photo picker button, a bare icon at the start of the field. */
@Composable
private fun AttachButton(onPick: () -> Unit) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    IconButton(onClick = onPick, modifier = Modifier.size(spacing.composerHeight)) {
        Icon(
            painter = painterResource(R.drawable.ic_image),
            contentDescription = stringResource(R.string.composer_attach_image),
            modifier = Modifier.size(spacing.icon),
            tint = colors.text,
        )
    }
}

/**
 * The image that goes with the next message, small, with a button that takes it off. While the image is still being
 * read there is only a spinner in its place.
 */
@Composable
private fun AttachmentRow(
    attachment: PreparedImage?,
    preparing: Boolean,
    onRemove: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val density = LocalDensity.current
    val edgePx = with(density) { spacing.attachmentThumbnail.roundToPx() }
    val bitmap = rememberImageBitmap(attachment?.bytes, edgePx)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(spacing.small)) {
        Box(
            modifier =
                Modifier
                    .size(spacing.attachmentThumbnail)
                    .clip(MaterialTheme.shapes.small)
                    .border(spacing.hairline, colors.borderStrong, MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center,
        ) {
            when {
                preparing -> {
                    CircularProgressIndicator(
                        modifier =
                            Modifier.size(spacing.icon).semantics {
                                contentDescription = ""
                            },
                        color = colors.accent,
                        strokeWidth = spacing.hairline * 2,
                    )
                }

                bitmap != null -> {
                    Image(
                        bitmap = bitmap,
                        contentDescription = stringResource(R.string.composer_attached_image),
                        modifier = Modifier.size(spacing.attachmentThumbnail),
                        contentScale = ContentScale.Crop,
                    )
                }

                else -> {
                    Icon(
                        painter = painterResource(R.drawable.ic_image),
                        contentDescription = stringResource(R.string.composer_attached_image),
                        modifier = Modifier.size(spacing.icon),
                        tint = colors.textMuted,
                    )
                }
            }
        }
        if (attachment != null && !preparing) {
            IconButton(onClick = onRemove, modifier = Modifier.size(spacing.minTouchTarget)) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.composer_remove_image),
                    modifier = Modifier.size(spacing.icon),
                    tint = colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun MicButton(dictation: DictationControl) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val description =
        stringResource(if (dictation.listening) R.string.composer_listening else R.string.composer_dictate)
    OutlinedIconButton(
        onClick = dictation.onToggle,
        modifier = Modifier.size(spacing.composerHeight),
        border = BorderStroke(spacing.hairline, if (dictation.listening) colors.accent else colors.borderStrong),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_mic),
            contentDescription = description,
            modifier = Modifier.size(spacing.icon),
            tint = if (dictation.listening) colors.accent else colors.text,
        )
    }
}

/**
 * The send disc. While there is nothing to send it is an outlined ring with a muted arrow, like the
 * mic, so it reads as off at a glance instead of as a grey disc on a grey ground.
 */
@Composable
private fun SendButton(
    enabled: Boolean,
    onSend: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val icon = @Composable {
        Icon(
            painter = painterResource(R.drawable.ic_send),
            contentDescription = stringResource(R.string.composer_send),
            modifier = Modifier.size(spacing.icon),
        )
    }
    if (enabled) {
        FilledIconButton(
            onClick = onSend,
            modifier = Modifier.size(spacing.composerHeight),
            colors =
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = colors.accent,
                    contentColor = colors.ground,
                ),
            content = icon,
        )
    } else {
        OutlinedIconButton(
            onClick = onSend,
            enabled = false,
            modifier = Modifier.size(spacing.composerHeight),
            border = BorderStroke(spacing.hairline, colors.borderStrong),
            colors = IconButtonDefaults.outlinedIconButtonColors(disabledContentColor = colors.textMuted),
            content = icon,
        )
    }
}

private const val MAX_LINES = 5
private const val DISABLED_ALPHA = 0.6f

@Preview(name = "Composer, ready", widthDp = 360)
@Composable
private fun ComposerReadyPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Composer(
                state = ComposerState("", "weather-app", canPrompt = true, canSend = false, canStop = false),
                onDraftChange = {},
                onSend = {},
                quickReplies = defaultQuickReplies(),
                onQuickReply = {},
                dictation = DictationControl(listening = false, onToggle = {}),
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}

@Preview(name = "Composer, agent working", widthDp = 412)
@Composable
private fun ComposerBusyPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Composer(
                state =
                    ComposerState(
                        "Then update the README",
                        "weather-app",
                        canPrompt = false,
                        canSend = false,
                        canStop = true,
                    ),
                onDraftChange = {},
                onSend = {},
                quickReplies = defaultQuickReplies(),
                onQuickReply = {},
                dictation = DictationControl(listening = true, onToggle = {}),
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}
