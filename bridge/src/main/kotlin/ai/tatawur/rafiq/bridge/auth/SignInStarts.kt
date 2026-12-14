package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.SignInRefusal

/**
 * Sign-ins started from a link you tapped in a session (ADR 0017, part 3), for `POST /sessions/{id}/sign-in`. Your
 * phone supplies the URL, where for a sign-in an agent reports the adapter does. Nothing else changes: the flow opens
 * through [AuthFlows.openRedirect] with every rule of ADR 0015, so the callback port must be eligible for this
 * session and listened on now. The URL is never logged, audited or repeated in an answer.
 *
 * In order, each step stopping at the first failure:
 *
 * 1. At most [CallbackRateLimit]'s calls per device, counted together with `POST /auth/{id}/callback`.
 * 2. The session exists and is visible.
 * 3. [AuthFlows.openRedirect] opens the flow, and its events go to the session's log.
 *
 * @param sessionExists true when the session exists and your phone may see it.
 * @param append writes an event to a session's log.
 * @param limit the same instance as the callback route's, so the two routes share one budget per device.
 */
class SignInStarts(
    private val flows: AuthFlows,
    private val sessionExists: suspend (sessionId: String) -> Boolean,
    private val append: suspend (sessionId: String, payload: EventPayload) -> Unit,
    private val limit: CallbackRateLimit,
    private val audit: AuditLog,
) {
    /** How a start ended, for the route to answer. */
    sealed interface Outcome {
        /** The flow opened, and `auth_required` with [authId] is in the session's log. */
        data class Started(
            val authId: String,
        ) : Outcome

        /** A rule refused the flow. Nothing opened. */
        data class Refused(
            val refusal: SignInRefusal,
        ) : Outcome

        /** Too many calls from this device, or too many sign-ins. Try again after [retryAfterSeconds]. */
        data class Throttled(
            val retryAfterSeconds: Long,
        ) : Outcome

        data object UnknownSession : Outcome
    }

    /** Counts a call by [deviceId], before its body is read. Returns null to go on, or the refusal to answer with. */
    fun admit(
        deviceId: String,
        sessionId: String,
    ): Outcome.Throttled? {
        val wait = limit.admit(deviceId) ?: return null
        return Outcome.Throttled(wait).also { audit.signInStart(deviceId, sessionId, null, auditOutcome(it)) }
    }

    /** Starts the sign-in at [url] for [sessionId], called by [deviceId] after [admit] let it in. */
    suspend fun start(
        deviceId: String,
        sessionId: String,
        url: String,
    ): Outcome {
        val outcome = if (sessionExists(sessionId)) open(sessionId, url) else Outcome.UnknownSession
        audit.signInStart(deviceId, sessionId, (outcome as? Outcome.Started)?.authId, auditOutcome(outcome))
        return outcome
    }

    private suspend fun open(
        sessionId: String,
        url: String,
    ): Outcome =
        when (val start = flows.openRedirect(sessionId, providerOf(url), url)) {
            is AuthFlows.Opened -> {
                start.events.forEach { append(sessionId, it) }
                Outcome.Started(start.id)
            }

            is AuthFlows.Refused -> {
                Outcome.Refused(refusalOf(start.reason))
            }

            // Rule 7 or 8: the session or the bridge has too many sign-ins open. A minute frees the session's share.
            AuthFlows.Limited -> {
                Outcome.Throttled(LIMITED_RETRY_SECONDS)
            }
        }

    private fun auditOutcome(outcome: Outcome): String =
        when (outcome) {
            is Outcome.Started -> "started"
            is Outcome.Refused -> "${AuthRelayErrorCodes.SIGN_IN_REFUSED}:${outcome.refusal.name.lowercase()}"
            is Outcome.Throttled -> AuthRelayErrorCodes.TOO_MANY_ATTEMPTS
            Outcome.UnknownSession -> "session_not_found"
        }

    companion object {
        private const val LIMITED_RETRY_SECONDS = 60L

        /**
         * The provider a card names, as for a sign-in an agent reports: a known provider's name, or the page's host
         * name in lowercase with no trailing dot ([SignInPage.parse]). Empty for a URL that is no sign-in page, which
         * [AuthFlows.openRedirect] refuses anyway.
         */
        internal fun providerOf(url: String): String = SignInPage.parse(url)?.let { it.provider ?: it.host }.orEmpty()

        /** The wire form of a refusal. */
        internal fun refusalOf(reason: RedirectRefusal): SignInRefusal =
            when (reason) {
                RedirectRefusal.RELAY_OFF -> SignInRefusal.RELAY_OFF
                RedirectRefusal.PORTS_UNKNOWN -> SignInRefusal.PORTS_UNKNOWN
                RedirectRefusal.NOT_A_REDIRECT_SIGN_IN -> SignInRefusal.NOT_A_REDIRECT_SIGN_IN
                RedirectRefusal.PORT_RESERVED -> SignInRefusal.PORT_RESERVED
                RedirectRefusal.PORT_NOT_LISTENING -> SignInRefusal.PORT_NOT_LISTENING
                RedirectRefusal.PORT_NOT_IN_SESSION -> SignInRefusal.PORT_NOT_IN_SESSION
            }
    }
}
