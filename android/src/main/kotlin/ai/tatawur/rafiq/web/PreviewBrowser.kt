package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.PreviewClosed
import ai.tatawur.rafiq.client.web.PreviewState
import ai.tatawur.rafiq.client.web.WebUrl
import ai.tatawur.rafiq.sessions.openInPhoneBrowser
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The preview browser, wired to its state holder. [onClose] leaves the screen. */
@Composable
fun PreviewBrowserRoute(
    viewModel: PreviewBrowserViewModel,
    onClose: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val couldNotOpen = stringResource(R.string.link_could_not_open)
    // A ticket opens the preview once. A browser that comes back, after a fold recreated the activity, needs a
    // new one, and one that leaves must not keep the spent URL.
    DisposableEffect(viewModel) {
        viewModel.resume()
        onDispose { viewModel.onBrowserLeft() }
    }
    PreviewBrowserScreen(
        state = state,
        onBrowserFailed = viewModel::onBrowserFailed,
        // Never openUri: it throws with the URL in its message when nothing can open it.
        onOpenOutside = { url ->
            if (!openInPhoneBrowser(context, url)) Toast.makeText(context, couldNotOpen, Toast.LENGTH_SHORT).show()
        },
        onClose = onClose,
        onHttpError = viewModel::onMainFrameHttpError,
        onRetry = viewModel::retry,
    )
}

/**
 * The preview browser (ADR 0015). It loads the one-time ticketed address your server returned, which lands
 * on the preview's own origin, and stays there. A link to another site's `https` page is not followed: a
 * dialog shows the real address and offers your phone's own browser.
 *
 * @param onOpenOutside opens an `https` address in the system browser, after you confirmed it.
 * @param onHttpError the main frame's load of a URL got an HTTP error status.
 * @param onRetry asks for a new ticket after a failure that allows one.
 */
@Composable
fun PreviewBrowserScreen(
    state: PreviewState,
    onBrowserFailed: () -> Unit,
    onOpenOutside: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onHttpError: (url: String) -> Unit = {},
    onRetry: () -> Unit = {},
) {
    var pageUrl by remember { mutableStateOf<String?>(null) }
    var outside by remember { mutableStateOf<String?>(null) }
    Column(modifier = modifier.fillMaxSize().safeDrawingPadding()) {
        BrowserBar(url = pageUrl, onClose = onClose)
        when (state) {
            PreviewState.Loading -> {
                Outcome(R.string.preview_loading, onClose = null)
            }

            is PreviewState.Open -> {
                val events =
                    object : WebEvents {
                        override fun onOfferOutside(url: String) {
                            outside = url
                        }

                        override fun onPage(url: String) {
                            pageUrl = url
                        }

                        override fun onLoadFailed(reason: LoadFailure) = onBrowserFailed()

                        override fun onRendererGone() = onBrowserFailed()

                        override fun onMainFrameHttpError(url: String) = onHttpError(url)
                    }
                LockedBrowser(
                    startUrl = state.ticketUrl,
                    policy = state.policy::decide,
                    autofill = false,
                    serviceWorkers = true,
                    events = events,
                    onLeave = onClose,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }

            is PreviewState.Closed -> {
                Outcome(closedText(state.reason), onClose, onRetry.takeIf { state.reason.retryable })
            }
        }
    }
    outside?.let { url ->
        OpenOutsideDialog(
            url = url,
            onOpen = {
                outside = null
                // The policy offers only https. Checked again here, at the door to another app.
                if (WebUrl.parse(url)?.scheme == "https") onOpenOutside(url)
            },
            onDismiss = { outside = null },
        )
    }
}

/** Shows the full address, not a link text, so you see where you would go before you go. */
@Composable
private fun OpenOutsideDialog(
    url: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.preview_outside_title)) },
        text = {
            Text(
                text = url,
                style = MaterialTheme.typography.labelSmall,
                color = RafiqTheme.colors.text,
            )
        },
        confirmButton = { TextButton(onClick = onOpen) { Text(stringResource(R.string.preview_outside_open)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.preview_outside_stay)) } },
    )
}

@StringRes
private fun closedText(reason: PreviewClosed): Int =
    when (reason) {
        PreviewClosed.ENDED -> R.string.preview_ended
        PreviewClosed.UNKNOWN -> R.string.preview_unknown
        PreviewClosed.UNSAFE_URL -> R.string.preview_unsafe_url
        PreviewClosed.TOO_MANY -> R.string.preview_too_many
        PreviewClosed.OFFLINE -> R.string.preview_offline
        PreviewClosed.FAILED -> R.string.preview_failed
    }

@Preview(name = "Preview, ended", widthDp = 360, heightDp = 400)
@Composable
private fun PreviewEndedPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            PreviewBrowserScreen(PreviewState.Closed(PreviewClosed.ENDED), {}, {}, {})
        }
    }
}

@Preview(name = "Preview, failed with retry", widthDp = 360, heightDp = 400)
@Composable
private fun PreviewFailedPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            PreviewBrowserScreen(PreviewState.Closed(PreviewClosed.FAILED), {}, {}, {})
        }
    }
}

@Preview(name = "Preview, open outside", widthDp = 360, heightDp = 400)
@Composable
private fun OpenOutsidePreview() {
    RafiqTheme {
        OpenOutsideDialog("https://docs.example.com/guide?from=weather-app", {}, {})
    }
}
