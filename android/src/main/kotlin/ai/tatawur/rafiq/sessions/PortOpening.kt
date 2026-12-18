package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.protocol.api.BusyPreview

/**
 * Every preview slot on your server is in use, and opening [port] at [path] needs one. The screen asks whether to
 * close [preview], the one used least recently, first. Nothing closes unless you say yes.
 */
data class ClosePreviewPrompt(
    val port: Int,
    val preview: BusyPreview,
    val path: String = ROOT_PATH,
) {
    // A query can carry a token. The path is never printed.
    override fun toString(): String = "ClosePreviewPrompt(port=$port, preview=$preview, path=<redacted>)"
}

/** A preview the screen opens once in the preview browser, at [path] on the dev server. */
data class PreviewToOpen(
    val previewId: String,
    val path: String = ROOT_PATH,
) {
    // A query can carry a token. The path is never printed.
    override fun toString(): String = "PreviewToOpen(previewId=$previewId, path=<redacted>)"
}

/**
 * The Previews sheet, while it shows.
 *
 * @property address what you typed in its address field.
 * @property problem why the last Go opened nothing, until you type again. Null when there is nothing to say.
 */
data class PreviewsSheetState(
    val address: String = "",
    val problem: AddressProblem? = null,
) {
    // What you typed may be a link that carries a token. It is never printed.
    override fun toString(): String = "PreviewsSheetState(address=<redacted>, problem=$problem)"
}

/** Why Go on the Previews sheet opened nothing. */
sealed interface AddressProblem {
    /** Nothing in this session listens on [port], so your server was not asked. */
    data class NotListening(
        val port: Int,
    ) : AddressProblem

    /** The address is one a link in the session could not open either, for [reason]. */
    data class Refused(
        val reason: LinkRefusal,
    ) : AddressProblem
}

/**
 * The preview whose last request is oldest, which ADR 0017 calls the one used least recently. Equal times fall
 * back to the id, so the same list always names the same preview. Null for an empty list.
 */
fun leastRecentlyUsed(previews: List<BusyPreview>): BusyPreview? =
    previews.minWithOrNull(compareBy<BusyPreview> { it.lastUsedAtMs }.thenBy { it.id })

/** The port you tapped Open on is no longer one the session listens on. */
data object PortGoneFeedback : Feedback {
    override val textRes = R.string.port_gone
}

/** Your server gave the port a preview, but the preview did not reach the session in time to open it. */
data object PreviewNotOpenedFeedback : Feedback {
    override val textRes = R.string.port_preview_not_opened
}

/** Every slot is still in use after the close you agreed to, or your server named none to close. */
data object SlotsBusyFeedback : Feedback {
    override val textRes = R.string.port_slots_busy
}
