package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.AuthKind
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
     */
    data class Browsing(
        val signIn: NoticeDetail.SignIn,
        val url: String,
        val policy: SignInNavigationPolicy,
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

    /** It did not work. The browser is closed and the screen says why. */
    data class Failed(
        val reason: SignInFailure,
    ) : SignInState
}

/** Why a sign-in could not finish from this phone. Each gets its own sentence on the screen. */
enum class SignInFailure {
    /** The sign-in is over: finished, expired, replaced by a newer one, or its session ended. */
    OVER,

    /** The sign-in URL is not one the browser may open. Nothing was loaded. */
    UNSAFE_URL,

    /** The callback was already sent once. A sign-in is relayed at most once. */
    ALREADY_USED,

    /** The tool on your server did not take the connection or did not answer in time. */
    UNREACHABLE,

    /** Your server refused the callback: it did not match the sign-in, or the tool's port changed hands. */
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
                current.update { state -> next(state, notice) }
            }
        }
    }

    private fun next(
        state: SignInState,
        notice: TimelineItem.Notice?,
    ): SignInState {
        val signIn = notice?.detail as? NoticeDetail.SignIn
        val url = notice?.url
        return when (state) {
            SignInState.Loading -> {
                when {
                    signIn == null || url == null -> SignInState.Failed(SignInFailure.OVER)
                    else -> open(signIn, url)
                }
            }

            // The flow ended before you finished it: expired, replaced, or its session ended.
            is SignInState.Browsing -> {
                if (signIn == null) SignInState.Failed(SignInFailure.OVER) else state
            }

            // Once the callback is on its way, the card going away is the expected outcome, not a failure.
            else -> {
                state
            }
        }
    }

    private fun open(
        signIn: NoticeDetail.SignIn,
        url: String,
    ): SignInState {
        val callbackPort = if (signIn.kind == AuthKind.REDIRECT) signIn.callbackPort else null
        val policy = SignInNavigationPolicy(callbackPort, bridgeOrigin)
        val opens = signIn.host != null && policy.decide(url, WebRequestKind.NAVIGATION) == WebDecision.Load
        return if (opens) SignInState.Browsing(signIn, url, policy) else SignInState.Failed(SignInFailure.UNSAFE_URL)
    }

    /**
     * The browser caught the callback [url]. Posts it to your server once and shows the status that comes back.
     * Ignored unless the browser is open on a redirect flow.
     */
    fun onIntercept(url: String) {
        val browsing = current.value as? SignInState.Browsing ?: return
        if (browsing.policy.callbackPort == null) return
        current.value = SignInState.Sending(browsing.signIn)
        scope.launch {
            current.value =
                when (val result = repository.postAuthCallback(authId, url)) {
                    is CommandResult.Ok -> SignInState.Delivered(browsing.signIn, result.value.upstreamStatus)
                    else -> SignInState.Failed(failureOf(result))
                }
        }
    }

    /** The page could not load or its renderer died. The browser closes. */
    fun onBrowserFailed() {
        current.update { state ->
            if (state is SignInState.Browsing) SignInState.Failed(SignInFailure.PAGE_FAILED) else state
        }
    }

    private fun failureOf(result: CommandResult<*>): SignInFailure =
        when (result) {
            is CommandResult.Failed -> {
                when (result.code) {
                    AuthRelayErrorCodes.AUTH_ALREADY_USED -> SignInFailure.ALREADY_USED
                    AuthRelayErrorCodes.AUTH_EXPIRED, AuthRelayErrorCodes.UNKNOWN_AUTH -> SignInFailure.OVER
                    AuthRelayErrorCodes.CALLBACK_UNREACHABLE -> SignInFailure.UNREACHABLE
                    AuthRelayErrorCodes.TOO_MANY_ATTEMPTS -> SignInFailure.TOO_MANY
                    else -> SignInFailure.REFUSED
                }
            }

            CommandResult.NotFound, CommandResult.Gone -> {
                SignInFailure.OVER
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
}
