package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.web.DeviceCode
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

// The sign-in and preview cards of ADR 0015. NoticeLine in TimelineItems.kt picks them for notices with a detail.

/**
 * A sign-in the agent asked for. It names the host of the sign-in page before anything opens, as ADR 0015
 * requires, because that host is the one thing you can check against a fake. A device code shows large, with a
 * copy button. The card goes away when the sign-in is resolved.
 *
 * @param onOpen opens the sign-in browser, or null when this card cannot open it.
 */
@Composable
fun SignInCard(
    signIn: NoticeDetail.SignIn,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    WebCard(modifier) {
        val host = signIn.host
        Text(
            text =
                if (host != null) {
                    stringResource(R.string.sign_in_card_title, host)
                } else {
                    stringResource(R.string.sign_in_card_no_host, signIn.provider)
                },
            style = MaterialTheme.typography.titleSmall,
            color = RafiqTheme.colors.needsYou,
        )
        Text(
            text = stringResource(R.string.sign_in_card_provider, signIn.provider),
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.textMuted,
        )
        signIn.code?.let { DeviceCode(it) }
        if (onOpen != null) {
            Button(
                onClick = onOpen,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = MaterialTheme.shapes.small,
            ) { Text(stringResource(R.string.sign_in_card_open)) }
        }
    }
}

/**
 * A dev server the agent started, which your phone can open. The label comes from a process name, so it is
 * shown as plain text and nothing else. An ended preview keeps its card, without the button.
 *
 * @param onOpen opens the preview browser, or null when this card cannot open it.
 */
@Composable
fun PreviewCard(
    preview: NoticeDetail.Preview,
    ended: Boolean,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    WebCard(modifier) {
        Text(
            text = stringResource(R.string.preview_card_title, preview.label),
            style = MaterialTheme.typography.titleSmall,
            color = if (ended) RafiqTheme.colors.textMuted else RafiqTheme.colors.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text =
                if (ended) {
                    stringResource(R.string.preview_card_ended)
                } else {
                    stringResource(R.string.preview_card_port, preview.port)
                },
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.textMuted,
        )
        if (!ended && onOpen != null) {
            OutlinedButton(
                onClick = onOpen,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(spacing.hairline, RafiqTheme.colors.borderStrong),
            ) { Text(stringResource(R.string.preview_card_open), color = RafiqTheme.colors.text) }
        }
    }
}

@Composable
private fun WebCard(
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = RafiqTheme.colors.surface,
        border = BorderStroke(spacing.hairline, RafiqTheme.colors.border),
    ) {
        Column(
            modifier = Modifier.padding(spacing.smallMedium),
            verticalArrangement = Arrangement.spacedBy(spacing.small),
        ) { content() }
    }
}

@Preview(name = "Sign-in and preview cards", widthDp = 360, heightDp = 640)
@Composable
private fun WebCardsPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
                verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.smallMedium),
            ) {
                SignInCard(
                    NoticeDetail.SignIn("au_1", "Example", AuthKind.REDIRECT, "login.example.com", null, CALLBACK_PORT),
                    onOpen = {},
                )
                SignInCard(
                    NoticeDetail.SignIn(
                        "au_2",
                        "Example",
                        AuthKind.DEVICE_CODE,
                        "login.example.com",
                        "ABCD-1234",
                        null,
                    ),
                    onOpen = {},
                )
                PreviewCard(NoticeDetail.Preview("pv_1", "vite on port 5173", DEV_PORT), ended = false, onOpen = {})
                PreviewCard(
                    NoticeDetail.Preview("pv_2", "node on port 3000 with a long label that wraps", OTHER_DEV_PORT),
                    ended = true,
                    onOpen = null,
                )
            }
        }
    }
}

private const val CALLBACK_PORT = 49152
private const val DEV_PORT = 5173
private const val OTHER_DEV_PORT = 3000
