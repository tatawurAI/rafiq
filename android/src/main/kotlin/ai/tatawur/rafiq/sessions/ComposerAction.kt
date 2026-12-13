package ai.tatawur.rafiq.sessions

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.ui.Modifier

/** What the composer's one round button does. */
internal enum class ComposerAction { DICTATE, SEND }

/**
 * The round button is the mic while there is nothing to send and while you dictate, and send otherwise, so the field
 * keeps the width of one button instead of two.
 *
 * @param listening null when the phone has no dictation.
 */
internal fun composerAction(
    draft: String,
    canSend: Boolean,
    listening: Boolean?,
): ComposerAction =
    when {
        listening == null -> ComposerAction.SEND
        listening -> ComposerAction.DICTATE
        draft.isBlank() && !canSend -> ComposerAction.DICTATE
        else -> ComposerAction.SEND
    }

/**
 * Takes an image pasted from the clipboard or sent by the keyboard, the first one when there are several, and hands
 * its content URI to [onPasted]. Any text in the same paste goes on into the field.
 */
@OptIn(ExperimentalFoundationApi::class) // contentReceiver is how a text field takes rich content.
internal fun Modifier.imagePaste(onPasted: (uri: String) -> Unit): Modifier =
    contentReceiver { content ->
        if (!content.hasMediaType(MediaType.Image)) return@contentReceiver content
        var first = true
        content.consume { item ->
            val uri = item.uri ?: return@consume false
            if (first) onPasted(uri.toString())
            first = false
            true
        }
    }
