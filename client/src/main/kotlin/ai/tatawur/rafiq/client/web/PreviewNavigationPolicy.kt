package ai.tatawur.rafiq.client.web

/**
 * Decides every URL the preview browser meets (ADR 0015, "The in-app browser for previews").
 *
 * - The preview's own origin loads, as a page, a frame or a sub-resource.
 * - Your server's host on any port, any other port of the preview's host (another preview) and any loopback
 *   address are blocked, whatever the kind of request.
 * - A page of another origin never loads here. A top-level navigation to another site's `https` page is
 *   offered to you, to open in the system browser after a confirmation that shows the real target.
 * - Sub-resources from other `https` origins load, so an app that pulls a font or a script from a CDN works.
 *   They do not become the page.
 * - Plain `http` and every other scheme are blocked.
 * - Apart from the preview's own origin, no request reaches a private network host (see
 *   [isPrivateNetworkHost]): not your tailnet, not your phone's network.
 *
 * @property previewOrigin the origin of the ticketed URL your server returned for this preview.
 * @property bridgeOrigin your server's origin. Its host is blocked on every port. Null only before pairing.
 */
class PreviewNavigationPolicy(
    val previewOrigin: WebOrigin,
    val bridgeOrigin: WebOrigin?,
) {
    /** What to do with [url], met as [kind]. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One early return per rule, in the order above.
    fun decide(
        url: String,
        kind: WebRequestKind,
    ): WebDecision {
        val parsed = WebUrl.parse(url) ?: return WebDecision.Block(BlockReason.MALFORMED)
        if (isBlankFrame(url, kind)) return WebDecision.Load
        if (parsed.scheme != HTTP && parsed.scheme != HTTPS) return WebDecision.Block(BlockReason.SCHEME)
        if (parsed.hasUserInfo) return WebDecision.Block(BlockReason.USER_INFO)
        val origin = parsed.origin ?: return WebDecision.Block(BlockReason.MALFORMED)
        if (origin == previewOrigin) return WebDecision.Load
        if (origin == bridgeOrigin) return WebDecision.Block(BlockReason.BRIDGE_ORIGIN)
        if (origin.host == previewOrigin.host) return WebDecision.Block(BlockReason.OTHER_PREVIEW)
        // After the preview's own origin, so a preview your server proxies on its own host still loads.
        if (origin.host == bridgeOrigin?.host) return WebDecision.Block(BlockReason.BRIDGE_ORIGIN)
        if (isLoopbackHost(origin.host)) return WebDecision.Block(BlockReason.LOOPBACK)
        if (origin.scheme == HTTP) return WebDecision.Block(BlockReason.CLEARTEXT)
        if (isPrivateNetworkHost(origin.host)) return WebDecision.Block(BlockReason.PRIVATE_NETWORK)
        return when (kind) {
            WebRequestKind.NAVIGATION -> WebDecision.OfferOutside
            WebRequestKind.FRAME_NAVIGATION, WebRequestKind.PAGE_REQUEST -> WebDecision.Block(BlockReason.OTHER_ORIGIN)
            WebRequestKind.SUB_RESOURCE -> WebDecision.Load
        }
    }

    companion object {
        /**
         * The policy for the ticketed URL [ticketUrl] that `POST /previews/{id}/open` returned for the preview
         * announced at [announcedUrl], or null when the app must not load it: the ticketed URL is not `https`,
         * carries user info, or is not on the announced origin. The app then opens nothing.
         */
        fun forTicket(
            announcedUrl: String,
            ticketUrl: String,
            bridgeOrigin: WebOrigin?,
        ): PreviewNavigationPolicy? {
            val announced = WebOrigin.of(announcedUrl)
            val ticket = WebOrigin.of(ticketUrl)
            val usable = ticket != null && ticket.scheme == HTTPS && ticket == announced && ticket != bridgeOrigin
            return if (usable) PreviewNavigationPolicy(ticket, bridgeOrigin) else null
        }
    }
}
