package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.WebDecision
import ai.tatawur.rafiq.client.web.WebRequestKind
import ai.tatawur.rafiq.client.web.WebUrl
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * A [LockedWebView] in a composable. It wipes the WebView store before it loads [startUrl] and again when it
 * leaves the composition, so a page's cookies and storage live exactly as long as the screen.
 *
 * [startUrl] loads only when [policy] says [WebDecision.Load] for it as a navigation. `loadUrl` does not pass
 * through `shouldOverrideUrlLoading`, so this is the policy's only chance to see the first page.
 *
 * Leaving the screen ends the page for good. Another screen on top, or a fold that recreates the activity, takes
 * the browser out of the composition, and the wipe on release takes the page's cookies and storage with it. On
 * return the browser starts again from [startUrl]: a sign-in starts over at the provider's first page, and a
 * preview needs a new ticket. This is on purpose. Keeping the WebView alive off screen would keep a provider's
 * session cookies past the screen they belong to.
 *
 * @param serviceWorkers see [LockedWebView.create].
 * @param onLeave called when system back has no page left to go back to.
 */
@Composable
internal fun LockedBrowser(
    startUrl: String,
    policy: WebPolicy,
    autofill: Boolean,
    serviceWorkers: Boolean,
    events: WebEvents,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val current by rememberUpdatedState(events)
    // The WebView reports to whatever events the latest composition passed, without being rebuilt.
    val forwarding =
        remember {
            object : WebEvents {
                override fun onIntercept(url: String) = current.onIntercept(url)

                override fun onOfferOutside(url: String) = current.onOfferOutside(url)

                override fun onPage(url: String) = current.onPage(url)

                override fun onLoadFailed(reason: LoadFailure) = current.onLoadFailed(reason)

                override fun onRendererGone() = current.onRendererGone()

                override fun onMainFrameHttpError(url: String) = current.onMainFrameHttpError(url)
            }
        }
    val webView = remember { LockedWebView.create(context, policy, forwarding, autofill, serviceWorkers) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    // Teardown is in AndroidView's onRelease below, which runs once the view has left the window.
    LaunchedEffect(webView) {
        WebStore.wipe(context, webView)
        if (policy.decide(startUrl, WebRequestKind.NAVIGATION) == WebDecision.Load) {
            webView.loadUrl(startUrl)
        } else {
            forwarding.onLoadFailed(LoadFailure.REFUSED)
        }
    }
    DisposableEffect(lifecycle, webView) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> webView.onPause()
                    Lifecycle.Event.ON_RESUME -> webView.onResume()
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    BackHandler { if (webView.canGoBack()) webView.goBack() else onLeave() }
    AndroidView(
        factory = { webView },
        modifier = modifier,
        // Wipes the store and destroys the WebView, which must not be attached any more when destroy() runs.
        onRelease = { LockedWebView.destroy(context, it) },
    )
}
