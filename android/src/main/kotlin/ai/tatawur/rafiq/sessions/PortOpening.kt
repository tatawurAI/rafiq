package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.api.BusyPreview

/**
 * Every preview slot on your server is in use, and opening [port] needs one. The screen asks whether to close
 * [preview], the one used least recently, first. Nothing closes unless you say yes.
 */
data class ClosePreviewPrompt(
    val port: Int,
    val preview: BusyPreview,
)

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
