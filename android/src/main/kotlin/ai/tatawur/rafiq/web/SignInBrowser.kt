package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.web.SignInFailure
import ai.tatawur.rafiq.client.web.SignInState
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import android.content.ClipData
import android.content.ClipboardManager
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/** The sign-in browser, wired to its state holder. [onClose] leaves the screen. */
@Composable
fun SignInBrowserRoute(
    viewModel: SignInBrowserViewModel,
    onClose: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SignInBrowserScreen(
        state = state,
        onIntercept = viewModel::onIntercept,
        onBrowserFailed = viewModel::onBrowserFailed,
        onClose = onClose,
    )
}

/**
 * The sign-in browser (ADR 0015). It opens the sign-in page your server sent in a [LockedBrowser]. For a
 * redirect sign-in, it catches the final redirect to the tool on your server and hands it over instead of
 * loading it, then shows only the tool's status and closes. For a device-code sign-in it shows the code, large,
 * with a copy button, and intercepts nothing.
 */
@Composable
fun SignInBrowserScreen(
    state: SignInState,
    onIntercept: (String) -> Unit,
    onBrowserFailed: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var pageUrl by remember { mutableStateOf<String?>(null) }
    val close by rememberUpdatedState(onClose)
    // The relay worked. Show the status for a moment, then go back to the session where the agent reports.
    if (state is SignInState.Delivered) {
        LaunchedEffect(Unit) {
            delay(DELIVERED_SHOWN_MS)
            close()
        }
    }
    Column(modifier = modifier.fillMaxSize().safeDrawingPadding()) {
        BrowserBar(url = pageUrl, onClose = onClose)
        when (state) {
            SignInState.Loading -> {
                Outcome(R.string.sign_in_loading, onClose = null)
            }

            is SignInState.Browsing -> {
                SecureWindow()
                SignInHeader(state.signIn)
                if (state.retry != null) RetryNote()
                val events =
                    object : WebEvents {
                        override fun onIntercept(url: String) = onIntercept(url)

                        override fun onPage(url: String) {
                            pageUrl = url
                        }

                        // Only the main frame reports failures, and a sign-in page that fails cannot go on.
                        override fun onLoadFailed(reason: LoadFailure) = onBrowserFailed()

                        override fun onRendererGone() = onBrowserFailed()
                    }
                LockedBrowser(
                    startUrl = state.url,
                    policy = state.policy::decide,
                    autofill = true,
                    serviceWorkers = false,
                    events = events,
                    onLeave = onClose,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }

            is SignInState.Sending -> {
                Outcome(R.string.sign_in_sending, onClose = null)
            }

            is SignInState.Delivered -> {
                val status = state.upstreamStatus
                val text =
                    if (status == null) {
                        stringResource(R.string.sign_in_delivered_no_status)
                    } else {
                        stringResource(R.string.sign_in_delivered, status)
                    }
                Outcome(text, onClose)
            }

            is SignInState.Failed -> {
                Outcome(failureText(state.reason), onClose)
            }
        }
    }
}

/** Your server refused the last callback for a reason this version does not know. The page starts over. */
@Composable
private fun RetryNote() {
    val spacing = RafiqTheme.spacing
    Text(
        text = stringResource(R.string.sign_in_retry),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.medium, vertical = spacing.small)
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * Blocks screenshots and the recent-apps thumbnail while the sign-in page shows, as Terminal does: the page
 * shows a provider password field and, for a device-code flow, the code.
 */
@Composable
private fun SecureWindow() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@StringRes
private fun failureText(reason: SignInFailure): Int =
    when (reason) {
        SignInFailure.OVER -> R.string.sign_in_over
        SignInFailure.UNSAFE_URL -> R.string.sign_in_unsafe_url
        SignInFailure.ALREADY_USED -> R.string.sign_in_already_used
        SignInFailure.EXPIRED -> R.string.sign_in_expired
        SignInFailure.UNKNOWN -> R.string.sign_in_unknown
        SignInFailure.INVALID_CALLBACK -> R.string.sign_in_invalid_callback
        SignInFailure.TARGET_REFUSED -> R.string.sign_in_target_refused
        SignInFailure.UNREACHABLE -> R.string.sign_in_unreachable
        SignInFailure.REFUSED -> R.string.sign_in_refused
        SignInFailure.TOO_MANY -> R.string.sign_in_too_many
        SignInFailure.OFFLINE -> R.string.sign_in_offline
        SignInFailure.PAGE_FAILED -> R.string.sign_in_page_failed
    }

/** Who asked, from your server, and the code for a device-code sign-in. Never anything from the page. */
@Composable
private fun SignInHeader(signIn: NoticeDetail.SignIn) {
    val spacing = RafiqTheme.spacing
    Surface(color = RafiqTheme.colors.ground, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = spacing.medium, vertical = spacing.small),
            verticalArrangement = Arrangement.spacedBy(spacing.xSmall),
        ) {
            Text(
                text = stringResource(R.string.sign_in_for_provider, signIn.provider),
                style = MaterialTheme.typography.bodySmall,
                color = RafiqTheme.colors.textMuted,
            )
            signIn.code?.let { DeviceCode(it) }
        }
    }
}

private const val DELIVERED_SHOWN_MS = 2_000L

private val previewSignIn =
    NoticeDetail.SignIn("au_1", "Example", AuthKind.DEVICE_CODE, "login.example.com", "ABCD-1234", null)

@Preview(name = "Sign-in, sending", widthDp = 360, heightDp = 400)
@Composable
private fun SignInSendingPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            SignInBrowserScreen(SignInState.Sending(previewSignIn), {}, {}, {})
        }
    }
}

@Preview(name = "Sign-in, delivered", widthDp = 360, heightDp = 400)
@Composable
private fun SignInDeliveredPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            SignInBrowserScreen(SignInState.Delivered(previewSignIn, PREVIEW_STATUS), {}, {}, {})
        }
    }
}

@Preview(name = "Sign-in, refused", widthDp = 360, heightDp = 400)
@Composable
private fun SignInFailedPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            SignInBrowserScreen(SignInState.Failed(SignInFailure.ALREADY_USED), {}, {}, {})
        }
    }
}

@Preview(name = "Device code", widthDp = 360)
@Composable
private fun DeviceCodePreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            SignInHeader(previewSignIn)
        }
    }
}

private const val PREVIEW_STATUS = 200
