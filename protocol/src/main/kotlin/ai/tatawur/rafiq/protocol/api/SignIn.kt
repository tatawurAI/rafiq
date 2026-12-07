package ai.tatawur.rafiq.protocol.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Body of `POST /auth/{id}/callback`: the final localhost redirect of a sign-in, caught by the sign-in browser on
 * your phone. The bridge checks it against the flow and sends at most one `GET` to the tool waiting on your server.
 *
 * The body is at most [MAX_AUTH_CALLBACK_BODY_BYTES]. A larger one gets 413 with
 * [AuthRelayErrorCodes.PAYLOAD_TOO_LARGE].
 *
 * @property url the redirect exactly as the browser was sent to it, at most [MAX_AUTH_CALLBACK_URL_CHARS]
 *   characters. It carries the authorization code, so it is a credential: it is never logged or stored, and no
 *   error message repeats it.
 */
@Serializable
data class AuthCallbackRequest(
    @SerialName("url") val url: String,
) {
    // Holds a credential, so it must never print one.
    override fun toString(): String = "AuthCallbackRequest(url=<redacted>)"
}

/**
 * Answer to a `POST /auth/{id}/callback` that reached the tool. The flow is spent either way. The bridge also
 * appends `auth_resolved`, and whether you are signed in is what the agent says next.
 *
 * @property delivered true when the request was sent to the tool and it answered.
 * @property upstreamStatus the HTTP status the tool answered with. Only the status line comes back, never the
 *   body or the headers. Null when the bridge did not get one.
 */
@Serializable
data class AuthCallbackResponse(
    @SerialName("delivered") val delivered: Boolean,
    @SerialName("upstream_status") val upstreamStatus: Int? = null,
)

/**
 * Error codes of `POST /auth/{id}/callback`. Branch on these, not on messages. No message repeats the URL you sent.
 * They sit beside [AuthErrorCodes], which are about the device token, not a provider sign-in.
 */
object AuthRelayErrorCodes {
    /** 400: the URL is not `http` to a loopback host on the flow's port, path and `state`, or it is malformed. */
    const val INVALID_CALLBACK_URL = "invalid_callback_url"

    /** 403: the flow's port is no longer listened on by a process of the session, or it is one of Rafiq's own. */
    const val CALLBACK_TARGET_REFUSED = "callback_target_refused"

    /** 404: there is no sign-in with this id. */
    const val UNKNOWN_AUTH = "unknown_auth"

    /** 409: the redirect for this sign-in was already sent. A sign-in is relayed at most once. */
    const val AUTH_ALREADY_USED = "auth_already_used"

    /** 410: the sign-in expired, was replaced by a newer one, or its session ended. */
    const val AUTH_EXPIRED = "auth_expired"

    /** 413: the body is larger than [MAX_AUTH_CALLBACK_BODY_BYTES]. The bridge answers this for any route. */
    const val PAYLOAD_TOO_LARGE = "payload_too_large"

    /** 429: too many callbacks from this device. The `Retry-After` header says how many seconds to wait. */
    const val TOO_MANY_ATTEMPTS = AuthErrorCodes.TOO_MANY_ATTEMPTS

    /** 502: the tool did not accept the connection or did not answer in time. */
    const val CALLBACK_UNREACHABLE = "callback_unreachable"
}

/** The longest callback URL the bridge accepts, in characters. */
const val MAX_AUTH_CALLBACK_URL_CHARS = 4096

/** The largest `POST /auth/{id}/callback` body the bridge reads, in bytes. */
const val MAX_AUTH_CALLBACK_BODY_BYTES = 8 * 1024
