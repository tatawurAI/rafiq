package ai.tatawur.rafiq.protocol.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Optional body of `POST /previews/{id}/open`: where in the preview to land once the ticket is swapped for a cookie.
 * The app sends it when you type a path in the preview's address bar. An empty body or `{}` lands on `/`, so an app
 * that sends no body keeps working.
 *
 * @property path the path on the preview's own origin, with an optional `?query`, for example `/api/health?full=1`.
 *   Null or absent means `/`. Your server accepts only a same-origin path: it starts with one `/`, has no backslash,
 *   no `#` fragment, no control or non-ASCII characters (percent-encode them), is at most 2048 characters, and does
 *   not start with `/__rafiq/`. Anything else is a 400 with [PreviewErrorCodes.INVALID_PREVIEW_PATH].
 */
@Serializable
data class PreviewOpenRequest(
    @SerialName("path") val path: String? = null,
) {
    // A query string can carry a token, so the path is never printed.
    override fun toString(): String = "PreviewOpenRequest(path=${if (path == null) "null" else "<redacted>"})"
}

/**
 * Answer to `POST /previews/{id}/open`: a one-time address that lets this phone into a preview. The app loads [url]
 * in the preview browser right away. The preview's proxy swaps the ticket in it for a cookie and redirects to the
 * path the request asked for, or to `/`.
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

/**
 * Error codes of the preview routes: `POST /previews/{id}/open`, `POST /previews/{id}/close` and
 * `POST /sessions/{id}/ports/{port}/preview`. Branch on these, not on messages.
 *
 * `POST /previews/{id}/close` answers 204, also for a preview that already ended, and 404 [UNKNOWN_PREVIEW] for an
 * id your server never had.
 */
object PreviewErrorCodes {
    /** 404: there is no preview with this id. */
    const val UNKNOWN_PREVIEW = "unknown_preview"

    /** 410: the preview ended. A `preview_ended` event says so too. */
    const val PREVIEW_ENDED = "preview_ended"

    /** 429: too many opens from this device. The `Retry-After` header says how many seconds to wait. */
    const val TOO_MANY_ATTEMPTS = AuthErrorCodes.TOO_MANY_ATTEMPTS

    /** 400 on `POST /previews/{id}/open`: the body is not JSON, or its path is not a same-origin path. */
    const val INVALID_PREVIEW_PATH = "invalid_preview_path"

    /** 404 on `POST /sessions/{id}/ports/{port}/preview`: no process of the session listens on that port now. */
    const val PORT_NOT_ELIGIBLE = "port_not_eligible"

    /** 409 on `POST /sessions/{id}/ports/{port}/preview`: every slot holds a preview. The body is [SlotsBusyError]. */
    const val SLOTS_BUSY = "slots_busy"
}

/**
 * 200 answer to `POST /sessions/{id}/ports/{port}/preview`: the preview that now holds a slot for the port. It has
 * the fields of [ai.tatawur.rafiq.protocol.EventPayload.PreviewAvailable], which the bridge also appends. The app
 * opens it like any preview, through `POST /previews/{id}/open`.
 *
 * @property url the preview's public origin on your server. It carries no ticket and is not opened directly.
 * @property label what is listening, as in [ai.tatawur.rafiq.protocol.OpenPort.label]. Untrusted text, shown as
 *   plain text.
 * @property port the port the dev server listens on, on your server.
 */
@Serializable
data class PortPreviewResponse(
    @SerialName("id") val id: String,
    @SerialName("url") val url: String,
    @SerialName("label") val label: String,
    @SerialName("port") val port: Int,
)

/**
 * A preview that holds a slot, in a [SlotsBusyError]. The app offers to close the one used least recently.
 *
 * @property label what is listening, as in [ai.tatawur.rafiq.protocol.OpenPort.label]. Untrusted text, shown as
 *   plain text.
 * @property lastUsedAtMs when a request last went through the preview, or when it opened if none has, in
 *   milliseconds since the Unix epoch.
 */
@Serializable
data class BusyPreview(
    @SerialName("id") val id: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("port") val port: Int,
    @SerialName("label") val label: String,
    @SerialName("last_used_at_ms") val lastUsedAtMs: Long,
)

/**
 * 409 body of `POST /sessions/{id}/ports/{port}/preview` when every slot holds a preview. It is an [ApiError] with
 * one more field, so a client that reads only [ApiError] still sees [PreviewErrorCodes.SLOTS_BUSY]. Your server
 * never closes a preview to make room: the app asks you first, then calls `POST /previews/{id}/close`.
 *
 * @property previews every preview that holds a slot, in no particular order.
 */
@Serializable
data class SlotsBusyError(
    @SerialName("error") val error: ApiErrorDetail,
    @SerialName("previews") val previews: List<BusyPreview>,
)
