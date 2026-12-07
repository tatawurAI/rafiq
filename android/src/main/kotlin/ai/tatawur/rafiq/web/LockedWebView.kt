package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.client.web.WebDecision
import ai.tatawur.rafiq.client.web.WebRequestKind
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.ClientCertRequest
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import java.io.ByteArrayInputStream

/**
 * Decides one URL for an in-app browser. The sign-in and preview browsers pass their `:client` policy here, so
 * every navigation and request goes through code the tests drive.
 */
fun interface WebPolicy {
    /** What to do with [url], met as [kind]. */
    fun decide(
        url: String,
        kind: WebRequestKind,
    ): WebDecision
}

/** What an in-app browser tells its screen. Every call arrives on the main thread. */
interface WebEvents {
    /** The page tried a URL the policy intercepts: the sign-in callback. It was not loaded. */
    fun onIntercept(url: String) {}

    /** The page tried to navigate to another site's `https` page. It was not loaded. */
    fun onOfferOutside(url: String) {}

    /** The main frame now shows [url], for the address bar. */
    fun onPage(url: String) {}

    /** The main frame could not load: a TLS error, a network error, or a Safe Browsing hit. */
    fun onLoadFailed(reason: LoadFailure) {}

    /** The page's renderer died. The screen must close, because the WebView is unusable. */
    fun onRendererGone() {}
}

/** Why the main frame did not load. The screen shows a sentence for each, never the page's own words. */
enum class LoadFailure {
    /** The certificate did not check out. The load was cancelled. */
    TLS,

    /** The page did not answer, or the network is down. */
    NETWORK,

    /** Safe Browsing knows the page as dangerous. */
    UNSAFE,

    /** The policy refused the first URL, so nothing was loaded. */
    REFUSED,
}

/**
 * Builds the one kind of WebView the app has, locked down as ADR 0015 requires. Both in-app browsers use it.
 *
 * What it guarantees:
 * - No `addJavascriptInterface`, here or anywhere else in the app. Pages cannot call into Kotlin.
 * - No file or content access, no file-URL privileges, no multiple windows or pop-ups, no downloads, no file
 *   chooser, no geolocation, camera or microphone. Every permission request is denied.
 * - Every top-level and frame navigation goes through [WebPolicy] in `shouldOverrideUrlLoading`, and every
 *   request, service workers' included, through it in `shouldInterceptRequest`. A blocked request gets an
 *   empty 403. That is how your server's origin and loopback addresses are kept out.
 * - A TLS error cancels the load. There is no "proceed".
 * - Mixed content is never allowed. Third-party cookies are off. Safe Browsing is on.
 * - The device token is never handed to it: no header, no cookie, no URL. The screens call [WebView.loadUrl]
 *   with a URL and nothing else.
 */
internal object LockedWebView {
    /**
     * A new locked-down WebView that asks [policy] about everything and reports to [events].
     *
     * @param autofill whether the system autofill service (your password manager) may fill the page. On for
     *   sign-in, where you type a provider password. Off for previews, as ADR 0015 says.
     */
    @SuppressLint("SetJavaScriptEnabled") // See lockDown: identity providers and dev servers need JavaScript.
    fun create(
        context: Context,
        policy: WebPolicy,
        events: WebEvents,
        autofill: Boolean,
    ): WebView =
        WebView(context).also { webView ->
            webView.settings.lockDown()
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, false)
            }
            webView.importantForAutofill =
                if (autofill) View.IMPORTANT_FOR_AUTOFILL_AUTO else View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            webView.isSaveEnabled = false
            webView.webViewClient = PolicyClient(policy, events)
            webView.webChromeClient = DenyingChromeClient
            // Downloads go nowhere: no listener would start one, and this one does nothing on purpose.
            webView.setDownloadListener { _, _, _, _, _ -> }
            ServiceWorkerGuard.install(policy)
        }

    // JavaScript is on because identity providers and dev servers do not work without it. What a page's script
    // can reach is what the policy, the permission denials and the absent JavaScript interface allow.
    @SuppressLint("SetJavaScriptEnabled")
    private fun WebSettings.lockDown() {
        javaScriptEnabled = true
        // Sign-in pages keep state in web storage. It is wiped when the screen closes (see WebStore).
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION") // Off by default since API 30. Set anyway so no future default can turn it on.
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION") // As above.
        allowUniversalAccessFromFileURLs = false
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        setGeolocationEnabled(false)
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        safeBrowsingEnabled = true
        @Suppress("DEPRECATION") // A no-op on new WebViews, kept so an old one does not save form data.
        saveFormData = false
        mediaPlaybackRequiresUserGesture = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
    }

    /** An empty 403, the answer to every request the policy does not load. */
    fun forbidden(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            FORBIDDEN,
            "Forbidden",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )

    /** Tears down [webView] after [WebStore.wipe]. The WebView is unusable afterwards. */
    fun destroy(
        context: Context,
        webView: WebView,
    ) {
        webView.stopLoading()
        webView.webChromeClient = null
        webView.setDownloadListener(null)
        WebStore.wipe(context, webView)
        ServiceWorkerGuard.uninstall()
        webView.destroy()
    }

    private const val FORBIDDEN = 403
}

/** Routes the WebView's navigation and request callbacks through the policy. */
private class PolicyClient(
    private val policy: WebPolicy,
    private val events: WebEvents,
) : WebViewClient() {
    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest,
    ): Boolean {
        val url = request.url.toString()
        val kind = if (request.isForMainFrame) WebRequestKind.NAVIGATION else WebRequestKind.FRAME_NAVIGATION
        return when (policy.decide(url, kind)) {
            WebDecision.Load -> {
                false
            }

            WebDecision.Intercept -> {
                events.onIntercept(url)
                true
            }

            WebDecision.OfferOutside -> {
                events.onOfferOutside(url)
                true
            }

            is WebDecision.Block -> {
                true
            }
        }
    }

    // Called on a WebView thread, not the main thread. It only decides; it reports nothing.
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        val kind = if (request.isForMainFrame) WebRequestKind.PAGE_REQUEST else WebRequestKind.SUB_RESOURCE
        return if (policy.decide(request.url.toString(), kind) == WebDecision.Load) null else LockedWebView.forbidden()
    }

    override fun onPageStarted(
        view: WebView,
        url: String,
        favicon: Bitmap?,
    ) {
        events.onPage(url)
    }

    override fun doUpdateVisitedHistory(
        view: WebView,
        url: String,
        isReload: Boolean,
    ) {
        events.onPage(url)
    }

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError,
    ) {
        // Never proceed. A sign-in page with a bad certificate is exactly what this browser must not show.
        handler.cancel()
        events.onLoadFailed(LoadFailure.TLS)
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        if (request.isForMainFrame) events.onLoadFailed(LoadFailure.NETWORK)
    }

    override fun onReceivedHttpAuthRequest(
        view: WebView,
        handler: HttpAuthHandler,
        host: String,
        realm: String,
    ) {
        handler.cancel()
    }

    override fun onReceivedClientCertRequest(
        view: WebView,
        request: ClientCertRequest,
    ) {
        request.cancel()
    }

    override fun onSafeBrowsingHit(
        view: WebView,
        request: WebResourceRequest,
        threatType: Int,
        callback: SafeBrowsingResponse,
    ) {
        callback.backToSafety(false)
        if (request.isForMainFrame) events.onLoadFailed(LoadFailure.UNSAFE)
    }

    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail,
    ): Boolean {
        // Returning true keeps the app alive. The screen closes and destroys this WebView.
        events.onRendererGone()
        return true
    }
}

/** Says no to everything a page can ask the browser for. */
private object DenyingChromeClient : WebChromeClient() {
    override fun onPermissionRequest(request: PermissionRequest) {
        request.deny()
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String,
        callback: GeolocationPermissions.Callback,
    ) {
        callback.invoke(origin, false, false)
    }

    override fun onShowFileChooser(
        webView: WebView,
        filePathCallback: ValueCallback<Array<android.net.Uri>>,
        fileChooserParams: FileChooserParams,
    ): Boolean {
        filePathCallback.onReceiveValue(null)
        return true
    }

    override fun onCreateWindow(
        view: WebView,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: android.os.Message,
    ): Boolean = false
}

/**
 * Service workers fetch outside the page, so `WebViewClient.shouldInterceptRequest` never sees their requests.
 * The controller is one per process, so this keeps the policy of the browser that is open and blocks every
 * service-worker request while none is.
 */
private object ServiceWorkerGuard {
    @Volatile
    private var policy: WebPolicy? = null

    private val client =
        object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                val current = policy ?: return LockedWebView.forbidden()
                val decision = current.decide(request.url.toString(), WebRequestKind.SUB_RESOURCE)
                return if (decision == WebDecision.Load) null else LockedWebView.forbidden()
            }
        }

    fun install(policy: WebPolicy) {
        this.policy = policy
        ServiceWorkerController.getInstance().apply {
            serviceWorkerWebSettings.allowContentAccess = false
            serviceWorkerWebSettings.allowFileAccess = false
            setServiceWorkerClient(client)
        }
    }

    fun uninstall() {
        policy = null
    }
}

/**
 * Deletes what a page could leave behind: cookies, web storage (local, session, IndexedDB and service worker
 * registrations), the HTTP cache, form data, saved HTTP auth and the back stack.
 *
 * ADR 0015 asks for a WebView profile of its own, deleted on close, and allows this fallback: delete the whole
 * WebView store. The app has no other WebView, so the whole store is only ever the in-app browsers' own. The
 * screens wipe when they open, in case the app was killed before the last close, and again when they close.
 */
internal object WebStore {
    /** Wipes the WebView store. [webView] is needed for the cache and form data, which have no global call. */
    fun wipe(
        context: Context,
        webView: WebView,
    ) {
        webView.clearHistory()
        webView.clearFormData()
        // true: the disk cache too, not only memory. It is shared by every WebView in the app.
        webView.clearCache(true)
        webView.clearSslPreferences()
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
        WebStorage.getInstance().deleteAllData()
        WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword()
    }
}
