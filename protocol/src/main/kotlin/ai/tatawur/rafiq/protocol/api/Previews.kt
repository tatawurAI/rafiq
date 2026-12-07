package ai.tatawur.rafiq.protocol.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Answer to `POST /previews/{id}/open`: a one-time address that lets this phone into a preview. The app loads [url]
 * in the preview browser right away. The preview's proxy swaps the ticket in it for a cookie and redirects to `/`.
 *
 * @property url the preview's origin with `/__rafiq/enter?ticket=...`. The ticket works once, for this device and
 *   this preview only, so the URL is a credential until it is used: it is never logged or stored.
 * @property expiresAtMs when the ticket lapses, in milliseconds since the Unix epoch. After that, ask again.
 */
@Serializable
data class PreviewOpenResponse(
    @SerialName("url") val url: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
) {
    // Holds a ticket, so it must never print one.
    override fun toString(): String = "PreviewOpenResponse(url=<redacted>, expiresAtMs=$expiresAtMs)"
}

/** Error codes of `POST /previews/{id}/open`. Branch on these, not on messages. */
object PreviewErrorCodes {
    /** 404: there is no preview with this id. */
    const val UNKNOWN_PREVIEW = "unknown_preview"

    /** 410: the preview ended. A `preview_ended` event says so too. */
    const val PREVIEW_ENDED = "preview_ended"

    /** 429: too many opens from this device. The `Retry-After` header says how many seconds to wait. */
    const val TOO_MANY_ATTEMPTS = AuthErrorCodes.TOO_MANY_ATTEMPTS
}
