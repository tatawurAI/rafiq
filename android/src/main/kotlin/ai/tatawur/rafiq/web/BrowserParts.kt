package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.WebUrl
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import android.content.ClipData
import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

// The pieces both in-app browsers share around the WebView: the address bar, the device code and the outcome line.

/** A device code, large enough to read across a desk, with a copy button. */
@Composable
internal fun DeviceCode(
    code: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val label = stringResource(R.string.sign_in_code_label)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        Text(
            text = code,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.headlineMedium.copy(fontFamily = plexMono),
            color = RafiqTheme.colors.needsYou,
        )
        IconButton(
            onClick = {
                context
                    .getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText(label, code))
            },
        ) {
            Icon(
                painterResource(R.drawable.ic_copy),
                contentDescription = stringResource(R.string.sign_in_copy_code),
                tint = RafiqTheme.colors.text,
            )
        }
    }
}

/**
 * One sentence in place of the browser, and a close button when there is nothing left to wait for.
 *
 * @param onRetry tries again, or null when trying again cannot help.
 */
@Composable
internal fun Outcome(
    @StringRes text: Int,
    onClose: (() -> Unit)?,
    onRetry: (() -> Unit)? = null,
) = Outcome(stringResource(text), onClose, onRetry)

@Composable
internal fun Outcome(
    text: String,
    onClose: (() -> Unit)?,
    onRetry: (() -> Unit)? = null,
) {
    val spacing = RafiqTheme.spacing
    Column(
        modifier = Modifier.fillMaxWidth().padding(spacing.large),
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
    ) {
        Text(
            text = text,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge,
            color = RafiqTheme.colors.text,
        )
        if (onClose != null) {
            Button(
                onClick = onClose,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = MaterialTheme.shapes.small,
            ) { Text(stringResource(R.string.web_back_to_session)) }
        }
        if (onRetry != null) {
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = MaterialTheme.shapes.small,
            ) { Text(stringResource(R.string.web_try_again)) }
        }
    }
}

/**
 * The browser's top bar: a close button and the host of the page on screen, read only, with a lock for `https`.
 * The host comes from the WebView's own URL, never from the page's title.
 *
 * @param url the main frame's URL, or null before the first page starts.
 */
@Composable
internal fun BrowserBar(
    url: String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val parsed = url?.let(WebUrl::parse)
    val secure = parsed?.scheme == "https"
    Surface(modifier = modifier.fillMaxWidth(), color = RafiqTheme.colors.surface) {
        Row(
            modifier = Modifier.padding(end = RafiqTheme.spacing.medium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.web_close),
                    tint = RafiqTheme.colors.text,
                )
            }
            if (secure) {
                Icon(
                    painterResource(R.drawable.ic_lock),
                    contentDescription = stringResource(R.string.web_secure),
                    tint = RafiqTheme.colors.textSecondary,
                    modifier = Modifier.size(RafiqTheme.spacing.icon),
                )
            }
            Text(
                text = parsed?.host ?: stringResource(R.string.web_loading),
                style = MaterialTheme.typography.labelLarge,
                color = RafiqTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        }
    }
}

@Preview(name = "Browser bar", widthDp = 360)
@Composable
private fun BrowserBarPreview() {
    RafiqTheme {
        BrowserBar(url = "https://login.example.com/authorize?client_id=weather-app", onClose = {})
    }
}

@Preview(name = "Browser bar, long host", widthDp = 280)
@Composable
private fun BrowserBarLongPreview() {
    RafiqTheme {
        BrowserBar(url = "https://a-very-long-identity-provider-name.login.example.com/", onClose = {})
    }
}
