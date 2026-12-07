package ai.tatawur.rafiq.client.web

/**
 * Decides every URL the sign-in browser meets (ADR 0015, "How the in-app browser works").
 *
 * - `https` to a public host loads, since a sign-in often passes through an identity provider. A loopback
 *   host, a private network host (see [isPrivateNetworkHost]) and your server's host on any port are blocked.
 * - A top-level navigation, redirects included, to `http` on `localhost`, `127.0.0.1` or `[::1]` with the
 *   flow's [callbackPort] written out, and with the path and `state` of [callback], is intercepted: the app
 *   posts it to your server instead of loading it. The same URL as a frame or a sub-resource is blocked, so a
 *   page cannot fire the callback from an `<img>` or an `<iframe>`, and cannot probe services on your phone.
 * - Every other `http` URL and every other scheme is blocked.
 *
 * @property callbackPort the `AuthRequired.callback_port` of a redirect flow, or null for a device-code
 *   flow, which intercepts nothing.
 * @property bridgeOrigin your server's origin. Its host is blocked on every port. Null only before pairing.
 * @property callback what the callback must look like, read from the sign-in URL. Null matches any path and
 *   `state`.
 */
class SignInNavigationPolicy(
    val callbackPort: Int?,
    val bridgeOrigin: WebOrigin?,
    val callback: CallbackMatch? = null,
) {
    /** What to do with [url], met as [kind]. */
    @Suppress("ReturnCount") // One early return per rule, in the order ADR 0015 states them.
    fun decide(
        url: String,
        kind: WebRequestKind,
    ): WebDecision {
        val parsed = WebUrl.parse(url) ?: return WebDecision.Block(BlockReason.MALFORMED)
        if (isBlankFrame(url, kind)) return WebDecision.Load
        if (parsed.scheme != HTTP && parsed.scheme != HTTPS) return WebDecision.Block(BlockReason.SCHEME)
        if (parsed.hasUserInfo) return WebDecision.Block(BlockReason.USER_INFO)
        val host = parsed.host ?: return WebDecision.Block(BlockReason.MALFORMED)
        if (host == bridgeOrigin?.host) return WebDecision.Block(BlockReason.BRIDGE_ORIGIN)
        if (parsed.scheme == HTTP) return decideHttp(parsed, host, kind)
        return when {
            isLoopbackHost(host) -> WebDecision.Block(BlockReason.LOOPBACK)
            isPrivateNetworkHost(host) -> WebDecision.Block(BlockReason.PRIVATE_NETWORK)
            else -> WebDecision.Load
        }
    }

    private fun decideHttp(
        url: WebUrl,
        host: String,
        kind: WebRequestKind,
    ): WebDecision =
        when {
            !isCallbackTarget(url, kind) && isLoopbackHost(host) -> WebDecision.Block(BlockReason.LOOPBACK)
            !isCallbackTarget(url, kind) -> WebDecision.Block(BlockReason.CLEARTEXT)
            callback?.matches(url) == false -> WebDecision.Block(BlockReason.CALLBACK_MISMATCH)
            else -> WebDecision.Intercept
        }

    private fun isCallbackTarget(
        url: WebUrl,
        kind: WebRequestKind,
    ): Boolean =
        kind == WebRequestKind.NAVIGATION &&
            callbackPort != null &&
            // As written, not canonical: your server compares the host string it receives.
            url.rawHost in CALLBACK_HOSTS &&
            // Written out, never the default 80: the callback names its port.
            url.port == callbackPort
}

/**
 * The path and `state` a sign-in's callback must carry, read from its sign-in URL, so that a page cannot make
 * the app post a callback of its own making.
 *
 * @property path the path of the sign-in URL's `redirect_uri`, or null when it has none: any path then matches.
 * @property state the sign-in URL's `state`, or null when it has none: any `state` then matches.
 */
data class CallbackMatch(
    val path: String?,
    val state: String?,
) {
    /** True when [url] has this path and exactly one `state`, equal to this one. */
    fun matches(url: WebUrl): Boolean {
        val pathMatches = path == null || url.path.ifEmpty { "/" } == path.ifEmpty { "/" }
        val stateMatches = state == null || url.queryValues("state") == listOf(state)
        return pathMatches && stateMatches
    }

    companion object {
        /** Reads the match from [signInUrl]. Null when the URL does not parse or repeats `state`/`redirect_uri`. */
        @Suppress("ReturnCount") // One early return per part of the sign-in URL that cannot be read.
        fun of(signInUrl: String): CallbackMatch? {
            val url = WebUrl.parse(signInUrl) ?: return null
            val states = url.queryValues("state") ?: return null
            val redirects = url.queryValues("redirect_uri") ?: return null
            if (states.size > 1 || redirects.size > 1) return null
            val path = redirects.firstOrNull()?.let { WebUrl.parse(it)?.path ?: return null }
            return CallbackMatch(path, states.firstOrNull())
        }
    }
}

/**
 * An empty frame that a page creates for itself. It fetches nothing, and sign-in pages and apps use them,
 * so the policies let a frame, and only a frame, become one.
 */
internal fun isBlankFrame(
    url: String,
    kind: WebRequestKind,
): Boolean = kind == WebRequestKind.FRAME_NAVIGATION && (url == "about:blank" || url == "about:srcdoc")
