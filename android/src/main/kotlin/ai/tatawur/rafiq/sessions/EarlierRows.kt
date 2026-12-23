package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.NoticeKind
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.ui.components.MarkdownText
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

/**
 * The row that holds a thread's earlier conversations, at the top of its chat. Tapping it shows them below it, or
 * folds them again. A divider under the closed row marks where the current conversation starts. While the open row
 * reads them from the cache it shows a spinner, and a line under it says how many of the oldest messages it leaves
 * out.
 */
@Composable
fun EarlierConversationRow(
    item: TimelineItem.EarlierConversation,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onLoadOlder: () -> Unit = {},
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val action =
        stringResource(if (item.expanded) R.string.earlier_conversation_hide else R.string.earlier_conversation_show)
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = spacing.minTouchTarget)
                    .clickable(role = Role.Button, onClickLabel = action, onClick = onToggle)
                    .padding(vertical = spacing.small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            Text(
                text = pluralStringResource(R.plurals.earlier_conversation, item.messages, item.messages),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = colors.textMuted,
            )
            if (item.loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(spacing.icon),
                    color = colors.textMuted,
                    strokeWidth = spacing.hairline * 2,
                )
            } else {
                Icon(
                    painter =
                        painterResource(if (item.expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
                    contentDescription = null,
                    modifier = Modifier.size(spacing.icon),
                    tint = colors.textMuted,
                )
            }
        }
        if (item.expanded && item.failed) EarlierNote(stringResource(R.string.earlier_load_older_failed))
        if (item.expanded && !item.hasOlder && item.notShown > 0) {
            EarlierNote(pluralStringResource(R.plurals.earlier_conversation_not_shown, item.notShown, item.notShown))
        }
        if (item.expanded && item.hasOlder) {
            EarlierPageButton(
                text =
                    if (item.notShown > 0) {
                        pluralStringResource(R.plurals.earlier_load_older, item.notShown, item.notShown)
                    } else {
                        stringResource(R.string.earlier_load_older_items)
                    },
                enabled = !item.loading,
                onClick = onLoadOlder,
            )
        }
        if (!item.expanded) HorizontalDivider(color = colors.border, thickness = spacing.hairline)
    }
}

/**
 * The end of an open earlier conversation's window, after "Load older" let its newest items go: "Load newer" reads
 * them again.
 */
@Composable
fun EarlierNewerRow(
    item: TimelineItem.EarlierNewer,
    onLoadNewer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (item.failed) EarlierNote(stringResource(R.string.earlier_load_newer_failed))
        EarlierNewerButton(item, onLoadNewer)
    }
}

@Composable
private fun EarlierNewerButton(
    item: TimelineItem.EarlierNewer,
    onLoadNewer: () -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        EarlierPageButton(
            text =
                if (item.notShown > 0) {
                    pluralStringResource(R.plurals.earlier_load_newer, item.notShown, item.notShown)
                } else {
                    stringResource(R.string.earlier_load_newer_items)
                },
            enabled = !item.loading,
            onClick = onLoadNewer,
        )
        if (item.loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(RafiqTheme.spacing.icon),
                color = RafiqTheme.colors.textMuted,
                strokeWidth = RafiqTheme.spacing.hairline * 2,
            )
        }
    }
}

/** A short line about the open window, such as a read that failed. */
@Composable
private fun EarlierNote(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(vertical = RafiqTheme.spacing.small),
        style = MaterialTheme.typography.labelMedium,
        color = RafiqTheme.colors.textMuted,
    )
}

@Composable
private fun EarlierPageButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = RafiqTheme.spacing.minTouchTarget),
    ) {
        Text(text = text, style = MaterialTheme.typography.labelLarge)
    }
}

@Preview(name = "Earlier conversation", widthDp = 360)
@Composable
private fun EarlierConversationRowPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.padding(RafiqTheme.spacing.medium)) {
                EarlierConversationRow(
                    TimelineItem.EarlierConversation("earlier:main", 1, "main", messages = 42, expanded = false),
                    onToggle = {},
                )
                EarlierConversationRow(
                    TimelineItem.EarlierConversation("earlier:main", 1, "main", messages = 1, expanded = true),
                    onToggle = {},
                )
                EarlierConversationRow(
                    TimelineItem.EarlierConversation(
                        "earlier:main",
                        1,
                        "main",
                        messages = 1_240,
                        expanded = true,
                        loading = true,
                    ),
                    onToggle = {},
                )
                EarlierConversationRow(
                    TimelineItem.EarlierConversation(
                        "earlier:main",
                        1,
                        "main",
                        messages = 1_240,
                        expanded = true,
                        notShown = 1_118,
                        hasOlder = true,
                    ),
                    onToggle = {},
                )
                EarlierConversationRow(
                    TimelineItem.EarlierConversation(
                        "earlier:main",
                        1,
                        "main",
                        messages = 1_240,
                        expanded = true,
                        notShown = 1_240,
                    ),
                    onToggle = {},
                )
            }
        }
    }
}

@Preview(name = "Load older and newer", widthDp = 360)
@Composable
private fun EarlierNewerRowPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.padding(RafiqTheme.spacing.medium)) {
                EarlierConversationRow(
                    TimelineItem.EarlierConversation(
                        "earlier:main",
                        1,
                        "main",
                        messages = 1_240,
                        expanded = true,
                        notShown = 1_118,
                        hasOlder = true,
                        failed = true,
                    ),
                    onToggle = {},
                )
                EarlierNewerRow(
                    TimelineItem.EarlierNewer("earlier:main", seq = 900, threadId = "main", notShown = 236),
                    onLoadNewer = {},
                )
                EarlierNewerRow(
                    TimelineItem.EarlierNewer(
                        "earlier:main",
                        seq = 900,
                        threadId = "main",
                        notShown = 236,
                        loading = true,
                    ),
                    onLoadNewer = {},
                )
                EarlierNewerRow(
                    TimelineItem.EarlierNewer(
                        "earlier:main",
                        seq = 900,
                        threadId = "main",
                        notShown = 236,
                        failed = true,
                    ),
                    onLoadNewer = {},
                )
            }
        }
    }
}
