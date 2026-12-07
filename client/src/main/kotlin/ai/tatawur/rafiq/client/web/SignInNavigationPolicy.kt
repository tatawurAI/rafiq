package ai.tatawur.rafiq.client.web

/**
 * Decides every URL the sign-in browser meets (ADR 0015, "How the in-app browser works").
 *
 * - `https` to any host loads, since a sign-in often passes through an identity provider, except a
 *   loopback host and your server's own origin.
 * - A top-level navigation, redirects included, to `http` on `localhost`, `127.0.0.1` or `[::1]` with the
 *   flow's [callbackPort] written out is intercepted: the app posts it to your server instead of loading it.
 *   The same URL as a frame or a sub-resource is blocked, so a page cannot fire the callback from an
 *   `<img>` or an `<iframe>`, and cannot probe services on your phone.
 * - Every other `http` URL and every other scheme is blocked.
 *
 * @property callbackPort the `AuthRequired.callback_port` of a redirect flow, or null for a device-code
 *   flow, which intercepts nothing.
 * @property bridgeOrigin your server's origin, blocked inside the browser. Null only before pairing.
 */
class SignInNavigationPolicy(
    val callbackPort: Int?,
    val bridgeOrigin: WebOrigin?,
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
        if (parsed.origin == bridgeOrigin) return WebDecision.Block(BlockReason.BRIDGE_ORIGIN)
        if (parsed.scheme == HTTP) {
            return when {
                isCallback(parsed, kind) -> WebDecision.Intercept
                isLoopbackHost(host) -> WebDecision.Block(BlockReason.LOOPBACK)
                else -> WebDecision.Block(BlockReason.CLEARTEXT)
            }
        }
        if (isLoopbackHost(host)) return WebDecision.Block(BlockReason.LOOPBACK)
        return WebDecision.Load
    }

    private fun isCallback(
        url: WebUrl,
        kind: WebRequestKind,
    ): Boolean =
        kind == WebRequestKind.NAVIGATION &&
            callbackPort != null &&
            url.host in CALLBACK_HOSTS &&
            // Written out, never the default 80: the callback names its port.
            url.port == callbackPort
}

/**
 * An empty frame that a page creates for itself. It fetches nothing, and sign-in pages and apps use them,
 * so the policies let a frame, and only a frame, become one.
 */
internal fun isBlankFrame(
    url: String,
    kind: WebRequestKind,
): Boolean = kind == WebRequestKind.FRAME_NAVIGATION && (url == "about:blank" || url == "about:srcdoc")
