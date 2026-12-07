package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.client.web.WebDecision
import ai.tatawur.rafiq.client.web.WebRequestKind

/**
 * The kind of a request `shouldInterceptRequest` sees. A frame's document is not a main-frame request, but it
 * becomes a page, so it is a [WebRequestKind.FRAME_NAVIGATION] and not a sub-resource: the preview browser
 * loads another site's script but never another site's page in a frame. `shouldOverrideUrlLoading` does not see
 * every frame load (an `<iframe src>` set by the page is one), so this is where frames are caught.
 *
 * The frame is recognised by its `Sec-Fetch-Dest` header (`iframe`, `frame`, `embed`, `object`, `fencedframe`).
 * Where the WebView does not pass that header, an `Accept` that asks for HTML first marks it, as a browser's
 * document requests do.
 */
internal fun requestKind(
    isForMainFrame: Boolean,
    headers: Map<String, String>,
): WebRequestKind {
    if (isForMainFrame) return WebRequestKind.PAGE_REQUEST
    val lower = headers.entries.associate { (name, value) -> name.lowercase() to value.trim().lowercase() }
    val dest = lower["sec-fetch-dest"]
    val isFrame =
        if (dest != null) {
            dest in FRAME_DESTINATIONS
        } else {
            lower["accept"].orEmpty().startsWith("text/html")
        }
    return if (isFrame) WebRequestKind.FRAME_NAVIGATION else WebRequestKind.SUB_RESOURCE
}

// Every destination whose response becomes a nested browsing context: a document of its own inside the page.
private val FRAME_DESTINATIONS = setOf("iframe", "frame", "embed", "object", "fencedframe")

/** What `shouldOverrideUrlLoading` does with a navigation. */
internal enum class NavigationAction {
    /** Let the WebView load it. */
    LOAD,

    /** Do not load it. Hand it to the screen as the sign-in callback. */
    INTERCEPT,

    /** Do not load it. Ask whether to open it in your phone's browser. */
    OFFER_OUTSIDE,

    /** Do not load it, and say nothing. */
    BLOCK,
}

/**
 * The action for a navigation the policy decided. A page may only bring up the "open outside" dialog from a
 * tap: one it navigates by script, in a loop or on a timer, is blocked quietly instead of nagging you.
 */
internal fun navigationAction(
    decision: WebDecision,
    hasGesture: Boolean,
): NavigationAction =
    when (decision) {
        WebDecision.Load -> NavigationAction.LOAD
        WebDecision.Intercept -> NavigationAction.INTERCEPT
        WebDecision.OfferOutside -> if (hasGesture) NavigationAction.OFFER_OUTSIDE else NavigationAction.BLOCK
        is WebDecision.Block -> NavigationAction.BLOCK
    }

/**
 * Who may decide service-worker requests. The service-worker client is one per process, but two browsers can be
 * alive at once for a moment, as one screen replaces another. Each browser installs itself as the owner and
 * uninstalls only itself, so the one closing never takes away the policy of the one opening.
 *
 * An owner with a null policy blocks every service-worker request, as the sign-in browser does. With no owner,
 * every request is blocked.
 */
internal class ServiceWorkerGate {
    private class Entry(
        val owner: Any,
        val policy: WebPolicy?,
    )

    @Volatile
    private var entry: Entry? = null

    /** Makes [owner] the one that decides, with [policy], or blocking everything when it is null. */
    @Synchronized
    fun install(
        owner: Any,
        policy: WebPolicy?,
    ) {
        entry = Entry(owner, policy)
    }

    /** Removes [owner], if it is still the one that decides. */
    @Synchronized
    fun uninstall(owner: Any) {
        if (entry?.owner === owner) entry = null
    }

    /** Whether a service worker may fetch [url]. */
    fun allows(url: String): Boolean = entry?.policy?.decide(url, WebRequestKind.SUB_RESOURCE) == WebDecision.Load
}

/** The steps of closing a browser, in the order [closeBrowser] runs them. */
internal interface BrowserTeardown {
    /** Stops the page and clears what lives in the WebView itself: history, form data, the HTTP cache. */
    fun stopAndClearView()

    /** Destroys the WebView, so no script of the page runs any more. */
    fun destroyView()

    /** Removes every cookie, and calls [done] once they are gone. */
    fun removeCookies(done: () -> Unit)

    /** Writes the cookie store to disk, now that it is empty. */
    fun flushCookies()

    /** Deletes web storage, service-worker registrations and saved HTTP auth. */
    fun deleteStorage()
}

/**
 * Closes a browser: the WebView is destroyed first, so a page cannot write a cookie or storage after the wipe,
 * and the cookie store is flushed only once the removal has finished, so the empty store is what reaches disk.
 */
internal fun closeBrowser(teardown: BrowserTeardown) {
    teardown.stopAndClearView()
    teardown.destroyView()
    teardown.removeCookies {
        teardown.flushCookies()
        teardown.deleteStorage()
    }
}
