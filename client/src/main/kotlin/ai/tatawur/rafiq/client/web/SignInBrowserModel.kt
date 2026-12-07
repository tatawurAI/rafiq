package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the sign-in browser shows. None of these holds the callback URL. */
sealed interface SignInState {
    /** Reading the sign-in from the session. */
    data object Loading : SignInState

    /**
     * The browser is open on [url].
     *
     * @property signIn provider, host and code from your server, never from the page.
     * @property retry why the last callback did not go through, when your server refused it in a way you can
     *   retry from the start of the sign-in. Null on the first try.
     */
    data class Browsing(
        val signIn: NoticeDetail.SignIn,
        val url: String,
        val policy: SignInNavigationPolicy,
        val retry: SignInFailure? = null,
    ) : SignInState

    /** The callback was caught and is on its way to your server. The browser is closed. */
    data class Sending(
        val signIn: NoticeDetail.SignIn,
    ) : SignInState

    /**
     * Your server sent the callback to the tool waiting there.
     *
     * @property upstreamStatus the tool's HTTP status, the only thing your server passes back. Whether you are
     *   signed in is what the agent says next.
     */
    data class Delivered(
        val signIn: NoticeDetail.SignIn,
        val upstreamStatus: Int?,
    ) : SignInState

    /** Your server says the sign-in finished while the browser was open, as a device-code flow does. */
    data object SignedIn : SignInState

    /** It did not work. The browser is closed and the screen says why. */
    data class Failed(
        val reason: SignInFailure,
    ) : SignInState
}

/** Why a sign-in could not finish from this phone. Each gets its own sentence on the screen. */
enum class SignInFailure {
    /** The sign-in is over: expired, replaced by a newer one, cancelled, or its session ended. */
    OVER,

    /** The tool that asked for the sign-in reported that it failed. */
    SIGN_IN_FAILED,

    /** The sign-in URL is not one the browser may open. Nothing was loaded. */
    UNSAFE_URL,

    /** The callback was already sent once. A sign-in is relayed at most once. `auth_already_used`. */
    ALREADY_USED,

    /** The sign-in expired, a newer one replaced it, or its session ended. `auth_expired`. */
    EXPIRED,

    /** Your server has no sign-in with this id, for example after it restarted. `unknown_auth`, or a 404. */
    UNKNOWN,

    /** The redirect did not match the sign-in's port, path or `state`, or was too long. `invalid_callback_url`. */
    INVALID_CALLBACK,

    /** The tool's port is no longer held by the session, or is one of Rafiq's own. `callback_target_refused`. */
    TARGET_REFUSED,

    /** The tool on your server did not take the connection or did not answer in time. */
    UNREACHABLE,

    /** Your server refused the callback for a reason this version does not know. */
    REFUSED,

    /** Your server is rate limiting callbacks from this phone. */
    TOO_MANY,

    /** Your server could not be reached. Nothing was sent. */
    OFFLINE,

    /** The sign-in page did not load: a certificate error, a network error, or a page known to be unsafe. */
    PAGE_FAILED,
}

/**
 * The state holder behind the sign-in browser (ADR 0015). It finds the sign-in in the session, decides whether
 * its URL may open at all, and relays the callback once.
 *
 * The callback URL carries an authorization code. It goes from [onIntercept] straight to
 * [SessionRepository.postAuthCallback] and is never kept in state, logged or retried. A second intercept, from
 * a page that redirects twice, is ignored.
 *
 * @param bridgeOrigin your server's origin, which the browser blocks. The screen does not open without one.
 */
class SignInBrowserModel(
    private val repository: SessionRepository,
    private val sessionId: String,
    private val authId: String,
    private val bridgeOrigin: WebOrigin,
    private val scope: CoroutineScope,
) {
    private val current = MutableStateFlow<SignInState>(SignInState.Loading)

    val state: StateFlow<SignInState> = current.asStateFlow()

    /** Follows the session, so a sign-in that ends while the browser is open closes it. */
    fun start() {
        scope.launch {
            repository.session(sessionId).collect { session ->
                val notice =
                    session.timelines.values
                        .flatten()
                        .firstOrNull { it is TimelineItem.Notice && it.key == "auth:$authId" } as? TimelineItem.Notice
                current.update { state -> next(state, notice, session.authOutcomes[authId]) }
            }
        }
    }

    private fun next(
        state: SignInState,
        notice: TimelineItem.Notice?,
        outcome: AuthOutcome?,
    ): SignInState {
        val signIn = notice?.detail as? NoticeDetail.SignIn
        val url = notice?.url
        return when (state) {
            SignInState.Loading -> {
                when {
                    signIn == null || url == null -> ended(outcome)
                    else -> open(signIn, url)
                }
            }

            // The flow ended while the browser was open. A device-code flow ends this way when it worked.
            is SignInState.Browsing -> {
                if (signIn == null) ended(outcome) else state
            }

            // Once the callback is on its way, the card going away is the expected outcome, not a failure.
            else -> {
                state
            }
        }
    }

    private fun ended(outcome: AuthOutcome?): SignInState =
        when (outcome) {
            AuthOutcome.COMPLETED -> SignInState.SignedIn
            AuthOutcome.FAILED -> SignInState.Failed(SignInFailure.SIGN_IN_FAILED)
            else -> SignInState.Failed(SignInFailure.OVER)
        }

    private fun open(
        signIn: NoticeDetail.SignIn,
        url: String,
    ): SignInState {
        val callbackPort = if (signIn.kind == AuthKind.REDIRECT) signIn.callbackPort else null
        val callback = CallbackMatch.of(url)
        val policy = SignInNavigationPolicy(callbackPort, bridgeOrigin, callback)
        val opens =
            signIn.host != null && callback != null && policy.decide(url, WebRequestKind.NAVIGATION) == WebDecision.Load
        return if (opens) SignInState.Browsing(signIn, url, policy) else SignInState.Failed(SignInFailure.UNSAFE_URL)
    }

    /**
     * The browser caught the callback [url]. Posts it to your server once and shows the status that comes back.
     * Ignored unless the browser is open and the policy intercepts [url]. A refusal your server gives for no
     * reason this version knows opens the browser again at the start, so you can retry.
     */
    fun onIntercept(url: String) {
        val browsing = current.value as? SignInState.Browsing ?: return
        if (browsing.policy.decide(url, WebRequestKind.NAVIGATION) != WebDecision.Intercept) return
        current.value = SignInState.Sending(browsing.signIn)
        scope.launch {
            val result = repository.postAuthCallback(authId, url)
            val failure = if (result is CommandResult.Ok) null else signInFailureFor(result)
            current.value =
                when {
                    result is CommandResult.Ok -> SignInState.Delivered(browsing.signIn, result.value.upstreamStatus)
                    failure == SignInFailure.REFUSED -> browsing.copy(retry = failure)
                    else -> SignInState.Failed(failure ?: SignInFailure.REFUSED)
                }
        }
    }

    /** The page could not load or its renderer died. The browser closes. */
    fun onBrowserFailed() {
        current.update { state ->
            if (state is SignInState.Browsing) SignInState.Failed(SignInFailure.PAGE_FAILED) else state
        }
    }
}

/** Why the callback did not go through, for each answer your server can give to `POST /auth/{id}/callback`. */
internal fun signInFailureFor(result: CommandResult<*>): SignInFailure =
    when (result) {
        is CommandResult.Failed -> {
            signInFailureForCode(result.code)
        }

        CommandResult.NotFound -> {
            SignInFailure.UNKNOWN
        }

        CommandResult.Gone -> {
            SignInFailure.ALREADY_USED
        }

        is CommandResult.RateLimited -> {
            SignInFailure.TOO_MANY
        }

        CommandResult.Offline -> {
            SignInFailure.OFFLINE
        }

        else -> {
            SignInFailure.REFUSED
        }
    }

private fun signInFailureForCode(code: String): SignInFailure =
    when (code) {
        AuthRelayErrorCodes.AUTH_ALREADY_USED -> SignInFailure.ALREADY_USED
        AuthRelayErrorCodes.AUTH_EXPIRED -> SignInFailure.EXPIRED
        AuthRelayErrorCodes.UNKNOWN_AUTH -> SignInFailure.UNKNOWN
        AuthRelayErrorCodes.INVALID_CALLBACK_URL -> SignInFailure.INVALID_CALLBACK
        AuthRelayErrorCodes.PAYLOAD_TOO_LARGE -> SignInFailure.INVALID_CALLBACK
        AuthRelayErrorCodes.CALLBACK_TARGET_REFUSED -> SignInFailure.TARGET_REFUSED
        AuthRelayErrorCodes.CALLBACK_UNREACHABLE -> SignInFailure.UNREACHABLE
        AuthRelayErrorCodes.TOO_MANY_ATTEMPTS -> SignInFailure.TOO_MANY
        else -> SignInFailure.REFUSED
    }
