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

    /** 422 on `POST /sessions/{id}/sign-in`: your server would not start it. The body is [SignInRefusedError]. */
    const val SIGN_IN_REFUSED = "sign_in_refused"
}

/**
 * Body of `POST /sessions/{id}/sign-in`: a sign-in link you tapped in the session, whose `redirect_uri` is a loopback
 * address. Your server checks it by the same rules as a sign-in an agent reports, and on success appends an
 * `auth_required` event for the session that the sign-in browser then opens.
 *
 * The answer is 200 [SignInStartResponse], 422 [SignInRefusedError], 404 `session_not_found`, or 429
 * [AuthRelayErrorCodes.TOO_MANY_ATTEMPTS], rate limited together with `POST /auth/{id}/callback`.
 *
 * @property url the sign-in URL as tapped. It may carry `state` or other values the flow depends on, so it is never
 *   logged and no answer repeats it.
 */
@Serializable
data class SignInRequest(
    @SerialName("url") val url: String,
) {
    // May hold a flow's state, so it must never print it.
    override fun toString(): String = "SignInRequest(url=<redacted>)"
}

/**
 * 200 answer to `POST /sessions/{id}/sign-in`.
 *
 * @property authId the id of the `auth_required` event your server appended. The app opens the sign-in browser on it.
 */
@Serializable
data class SignInStartResponse(
    @SerialName("auth_id") val authId: String,
)

/** Why your server would not start a tapped sign-in, in a [SignInRefusedError]. */
@Serializable
enum class SignInRefusal {
    /** The sign-in relay is off on your server. */
    @SerialName("relay_off")
    RELAY_OFF,

    /** Your server cannot tell which ports the session's processes listen on. */
    @SerialName("ports_unknown")
    PORTS_UNKNOWN,

    /** The URL is not a public `https` page with one loopback `http` `redirect_uri` that names a port. */
    @SerialName("not_a_redirect_sign_in")
    NOT_A_REDIRECT_SIGN_IN,

    /** The redirect port is one of Rafiq's own. */
    @SerialName("port_reserved")
    PORT_RESERVED,

    /** Nothing listens on the redirect port now. */
    @SerialName("port_not_listening")
    PORT_NOT_LISTENING,

    /** The redirect port is listened on by a process outside the session. */
    @SerialName("port_not_in_session")
    PORT_NOT_IN_SESSION,

    /** A reason this build does not know, from a newer bridge. */
    @SerialName("unknown")
    UNKNOWN,
}

/**
 * 422 body of `POST /sessions/{id}/sign-in`. It is an [ApiError] with one more field, so a client that reads only
 * [ApiError] still sees [AuthRelayErrorCodes.SIGN_IN_REFUSED]. Neither field repeats the URL.
 */
@Serializable
data class SignInRefusedError(
    @SerialName("error") val error: ApiErrorDetail,
    @SerialName("refusal") val refusal: SignInRefusal = SignInRefusal.UNKNOWN,
)

/** The longest callback URL the bridge accepts, in characters. */
const val MAX_AUTH_CALLBACK_URL_CHARS = 4096

/** The largest `POST /auth/{id}/callback` body the bridge reads, in bytes. */
const val MAX_AUTH_CALLBACK_BODY_BYTES = 8 * 1024
