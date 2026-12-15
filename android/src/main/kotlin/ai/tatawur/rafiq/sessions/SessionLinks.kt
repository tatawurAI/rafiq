package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.LinkOpen
import ai.tatawur.rafiq.client.web.LinkOpener
import ai.tatawur.rafiq.client.web.LinkProblem
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.LinkTarget
import ai.tatawur.rafiq.client.web.holdsSignIn
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.ui.components.LinkLongPress
import ai.tatawur.rafiq.ui.components.LocalLinkLongPress
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * The links of the session on screen: a tap goes to [LinkOpener.onTap], a long-press to [LinkOpener.copyOf].
 * Null outside a session, where [SessionContent] then opens and copies nothing.
 */
val LocalSessionLinks = staticCompositionLocalOf<LinkOpener?> { null }

/**
 * The [UriHandler] inside a session's content. Compose's text links and the Markdown renderer open links through
 * [LocalUriHandler], so this one hands every link to the session's classifier and never to the system.
 */
class SessionUriHandler(
    private val onTap: ((url: String) -> Unit)?,
) : UriHandler {
    override fun openUri(uri: String) {
        onTap?.invoke(uri)
    }
}

/**
 * Wraps content that shows what a session wrote: messages, tool output, notices. A link tapped in it goes to
 * [LocalSessionLinks], and so through the classifier (ADR 0017). A link held in it is copied, as the prompt's
 * Copy would copy it, and opens nothing. App chrome and the browsers stay outside.
 */
@Composable
fun SessionContent(content: @Composable () -> Unit) {
    val links = LocalSessionLinks.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val label = stringResource(R.string.link_copy)
    val namedLabel = stringResource(R.string.link_copy_named)
    val handler = remember(links) { SessionUriHandler(links?.let { it::onTap }) }
    val onLongPress: LinkLongPress? =
        remember(links, context, haptics, label, namedLabel) {
            links?.let { opener ->
                LinkLongPress(copyLabel = { namedLabel.format(it) }) { url ->
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    val copy = opener.copyOf(url)
                    copyLink(context, label, copy.url, copy.sensitive)
                }
            }
        }
    CompositionLocalProvider(
        LocalUriHandler provides handler,
        LocalLinkLongPress provides onLongPress,
        content = content,
    )
}

/**
 * Shows the prompt of [links] and carries out what it opens: a public page in your phone's own browser, a
 * sign-in in the sign-in browser through [onOpenSignIn]. A page that cannot open says so, without the URL.
 * Call it once per session screen.
 */
@Composable
fun SessionLinkPrompt(
    links: LinkOpener,
    onOpenSignIn: ((authId: String) -> Unit)?,
) {
    val context = LocalContext.current
    val openSignIn by rememberUpdatedState(onOpenSignIn)
    // Leaving the session screen ends what it started: a sign-in still waiting for its card does not open later.
    DisposableEffect(links) { onDispose { links.screenGone() } }
    LaunchedEffect(links) {
        links.opens.collect { open ->
            when (open) {
                is LinkOpen.OutsideBrowser -> if (!openInPhoneBrowser(context, open.url)) links.openFailed(open.url)
                is LinkOpen.SignIn -> openSignIn?.invoke(open.authId)
            }
        }
    }
    val prompt by links.prompt.collectAsStateWithLifecycle()
    val label = stringResource(R.string.link_copy)
    prompt?.let { shown ->
        LinkPromptDialog(
            prompt = shown,
            onOpen = links::confirm,
            onCopy = {
                copyLink(context, label, shown.url, sensitive = shown.holdsSignIn)
                links.dismiss()
            },
            onDismiss = links::dismiss,
        )
    }
}

/**
 * Asks before a tapped link opens, or says why it did not. Copy is offered in every state. Only a public page's
 * URL is shown, because that is the target you confirm. A refusal never repeats the URL.
 */
@Composable
internal fun LinkPromptDialog(
    prompt: LinkPrompt,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val text = promptText(prompt)
    val asks = prompt is LinkPrompt.Confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small)) {
                text.target?.let {
                    // The host comes first and stays in view. A long tail is cut, never the start.
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = plexMono),
                        maxLines = TARGET_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(text.body, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            if (asks) {
                TextButton(onClick = onOpen) { Text(stringResource(R.string.link_open)) }
            } else {
                TextButton(onClick = onCopy) { Text(stringResource(R.string.link_copy)) }
            }
        },
        dismissButton = {
            if (asks) {
                TextButton(onClick = onCopy) { Text(stringResource(R.string.link_copy)) }
            }
            TextButton(onClick = onDismiss) {
                val cancels = asks || prompt is LinkPrompt.Opening
                Text(stringResource(if (cancels) R.string.link_cancel else R.string.link_close))
            }
        },
    )
}

@Preview(name = "Public page", widthDp = 360)
@Composable
private fun PublicPagePreview() {
    val url = "https://example.com/docs/setup"
    RafiqTheme { LinkPromptDialog(LinkPrompt.Confirm(url, LinkTarget.PublicPage(url)), {}, {}, {}) }
}

@Preview(name = "Port", widthDp = 360)
@Composable
private fun PortPreview() {
    RafiqTheme {
        LinkPromptDialog(
            LinkPrompt.Confirm("http://localhost:5173/", LinkTarget.LoopbackPort(PREVIEW_PORT)),
            {},
            {},
            {},
        )
    }
}

@Preview(name = "Sign-in", widthDp = 360)
@Composable
private fun SignInPreview() {
    val url = "https://login.example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"
    RafiqTheme {
        LinkPromptDialog(LinkPrompt.Confirm(url, LinkTarget.RedirectSignIn(url, PREVIEW_CALLBACK_PORT)), {}, {}, {})
    }
}

@Preview(name = "Refused", widthDp = 360)
@Composable
private fun RefusedPreview() {
    RafiqTheme {
        LinkPromptDialog(LinkPrompt.Refused("https://nas.local/", LinkRefusal.PRIVATE_NETWORK), {}, {}, {})
    }
}

@Preview(name = "Sign-in refused", widthDp = 360)
@Composable
private fun SignInRefusedPreview() {
    val url = "https://login.example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"
    val problem = LinkProblem.SignInRefused(SignInRefusal.PORT_NOT_LISTENING)
    RafiqTheme { LinkPromptDialog(LinkPrompt.NotOpened(url, problem), {}, {}, {}) }
}

private const val PREVIEW_PORT = 5173
private const val PREVIEW_CALLBACK_PORT = 8085

private const val TARGET_MAX_LINES = 6
