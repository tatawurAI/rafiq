package ai.tatawur.rafiq.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult

/**
 * What holding a link in text does. [onLongPress] gets the link's URL. [copyLabel] names the same action for
 * TalkBack, given the link's text.
 */
class LinkLongPress(
    val copyLabel: (linkText: String) -> String,
    val onLongPress: (url: String) -> Unit,
)

/**
 * How text handles a held link. Null, the default, leaves a long-press to the text as before. A session's
 * content sets it to copy the link.
 */
val LocalLinkLongPress = staticCompositionLocalOf<LinkLongPress?> { null }

/** A link a long-press can copy: the [text] it shows and the [url] it opens. */
internal data class HeldLink(
    val text: String,
    val url: String,
)

/** Every [LinkAnnotation.Url] link in this text, in reading order. */
internal fun AnnotatedString.heldLinks(): List<HeldLink> =
    getLinkAnnotations(0, length)
        .sortedBy { it.start }
        .mapNotNull { range ->
            (range.item as? LinkAnnotation.Url)?.let { HeldLink(substring(range.start, range.end), it.url) }
        }

/**
 * The URL of the link that covers the character at [index], or null when no link covers it. Only
 * [LinkAnnotation.Url] links count: they are the ones a tap opens.
 */
internal fun AnnotatedString.urlAt(index: Int): String? {
    if (index !in indices) return null
    return getLinkAnnotations(index, index + 1).firstNotNullOfOrNull { (it.item as? LinkAnnotation.Url)?.url }
}

/**
 * The index of the character drawn under [position], or null when [position] falls outside every
 * character: past the end of a line, or above or below the text. A tap on the right half of a character
 * gives the offset after it, so the character before that offset is checked as well.
 */
internal fun TextLayoutResult.characterAt(position: Offset): Int? {
    val line = getLineForVerticalPosition(position.y)
    val onLine = position.y in 0f..size.height.toFloat() && position.x in getLineLeft(line)..getLineRight(line)
    if (!onLine) return null
    val offset = getOffsetForPosition(position)
    val lineText = getLineStart(line) until getLineEnd(line)
    return listOf(offset - 1, offset).firstOrNull { index ->
        index in lineText && getBoundingBox(index).let { position.x >= it.left && position.x <= it.right }
    }
}

/**
 * Calls [links]' `onLongPress` with the URL of a link held still under the finger for the long-press timeout,
 * and then keeps the rest of that press from reaching the text, so the link does not also open as a tap.
 *
 * It watches in the [PointerEventPass.Initial] pass, before the text's own link handling, and touches
 * nothing else: a press off a link, a tap, a press that moves past the touch slop and a second finger all
 * go on to the text and the list around it as before. [laidOut] holds the text's layout, whose coordinates
 * must match this modifier's, so place it after any padding. The gesture reads the holder on every press, so
 * a text that changes, such as a streaming reply, is always looked up in its newest layout. Null [links]
 * adds nothing.
 */
fun Modifier.copyLinkOnLongPress(
    links: LinkLongPress?,
    laidOut: LaidOut,
): Modifier {
    if (links == null) return this
    return pointerInput(links, laidOut) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val layout = laidOut.current() ?: return@awaitEachGesture
            val url =
                layout.characterAt(down.position)?.let { layout.layoutInput.text.urlAt(it) }
                    ?: return@awaitEachGesture
            val endedEarly = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { endsBeforeHeld(down) }
            if (endedEarly != null) return@awaitEachGesture
            links.onLongPress(url)
            consumeUntilUp()
        }
    }
}

/**
 * Offers TalkBack a "Copy link" action for each link in [text], which does what holding it does. TalkBack
 * cannot hold a link, so without this a copy would need the prompt. Null [links] or no links adds nothing.
 */
fun Modifier.copyLinkActions(
    links: LinkLongPress?,
    text: AnnotatedString,
): Modifier {
    val held = text.heldLinks()
    if (links == null || held.isEmpty()) return this
    return semantics {
        customActions =
            held.map { link ->
                CustomAccessibilityAction(links.copyLabel(link.text)) {
                    links.onLongPress(link.url)
                    true
                }
            }
    }
}

/**
 * Waits until the press of [down] stops being a still long-press: the finger lifts, moves past the touch
 * slop, another finger lands, or something else takes the gesture. Returns true when it does. Runs under
 * the long-press timeout, so a still press never returns.
 */
private suspend fun AwaitPointerEventScope.endsBeforeHeld(down: PointerInputChange): Boolean {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == down.id }
        val still = change != null && (change.position - down.position).getDistance() <= viewConfiguration.touchSlop
        val held = still && change.pressed && !change.isConsumed
        val otherFinger = event.changes.any { it.id != down.id && it.pressed }
        if (!held || otherFinger) return true
    }
}

/** Consumes every change until all fingers lift, so neither the text's link nor the list sees this press. */
private suspend fun AwaitPointerEventScope.consumeUntilUp() {
    do {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
}
