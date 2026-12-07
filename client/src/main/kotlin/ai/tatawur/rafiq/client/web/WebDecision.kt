package ai.tatawur.rafiq.client.web

/**
 * Where a URL reaches the in-app browser. The WebView reports each of these through a different callback,
 * and the policies treat them differently.
 */
enum class WebRequestKind {
    /** The main frame is about to move to a new page, including a redirect (`shouldOverrideUrlLoading`). */
    NAVIGATION,

    /** A frame inside the page is about to move to a new page (`shouldOverrideUrlLoading`, not main frame). */
    FRAME_NAVIGATION,

    /** The request that fetches the main frame's document (`shouldInterceptRequest`, main frame). */
    PAGE_REQUEST,

    /** Any other request the page or a service worker makes: scripts, images, `fetch`, frame documents. */
    SUB_RESOURCE,
}

/** What the in-app browser does with one URL. */
sealed interface WebDecision {
    /** Load it normally. */
    data object Load : WebDecision

    /**
     * Do not load it. It is the sign-in callback: the app posts the URL to your server, which delivers it
     * to the tool waiting there. Only ever returned for [WebRequestKind.NAVIGATION].
     */
    data object Intercept : WebDecision

    /**
     * Do not load it here. It is another site's `https` page, which the preview browser may open in the
     * system browser after you confirm the real target. Only ever returned for [WebRequestKind.NAVIGATION].
     */
    data object OfferOutside : WebDecision

    /** Do not load it, and do nothing else. [reason] is for tests and for the debug log, never for the page. */
    data class Block(
        val reason: BlockReason,
    ) : WebDecision
}

/** Which rule blocked a URL. */
enum class BlockReason {
    /** Not a URL the strict parser can read, or longer than any real one. */
    MALFORMED,

    /** A scheme other than `https`, or `http` for the callback: `intent:`, `file:`, `content:` and so on. */
    SCHEME,

    /** User info (`user@host`) in the URL, which only ever serves to disguise the host. */
    USER_INFO,

    /** Plain `http` to anything but the sign-in callback. */
    CLEARTEXT,

    /** A loopback address on your phone, other than the one top-level callback navigation. */
    LOOPBACK,

    /** Your server's own origin, which holds the API that starts sessions and approves tools. */
    BRIDGE_ORIGIN,

    /** Another port of the preview's host: another preview, or your server itself. */
    OTHER_PREVIEW,

    /** A page from another origin where only the preview's own origin may load. */
    OTHER_ORIGIN,

    /**
     * A host that is not a public name: an IP literal, a single-label name, a local or private network name, or
     * a tailnet name. Only the preview's own origin may be one.
     */
    PRIVATE_NETWORK,

    /**
     * A navigation to the callback host and port whose path or `state` differs from the sign-in's own
     * `redirect_uri` and `state`. It is not posted to your server.
     */
    CALLBACK_MISMATCH,
}
