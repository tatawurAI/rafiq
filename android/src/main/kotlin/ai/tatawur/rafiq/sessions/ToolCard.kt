package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.NoticeKind
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.web.findLinks
import ai.tatawur.rafiq.files.editTarget
import ai.tatawur.rafiq.files.nameOf
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.ui.components.LaidOut
import ai.tatawur.rafiq.ui.components.LocalLinkLongPress
import ai.tatawur.rafiq.ui.components.copyLinkActions
import ai.tatawur.rafiq.ui.components.copyLinkOnLongPress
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview

@DrawableRes
private fun toolIcon(kind: ToolCallKind): Int =
    when (kind) {
        ToolCallKind.EDIT -> R.drawable.ic_tool_edit
        ToolCallKind.COMMAND -> R.drawable.ic_tool_command
        ToolCallKind.SEARCH -> R.drawable.ic_tool_search
        ToolCallKind.READ -> R.drawable.ic_tool_read
        ToolCallKind.FETCH -> R.drawable.ic_tool_fetch
        ToolCallKind.OTHER -> R.drawable.ic_tool_other
    }

@StringRes
private fun toolLabel(kind: ToolCallKind): Int =
    when (kind) {
        ToolCallKind.EDIT -> R.string.tool_edit
        ToolCallKind.COMMAND -> R.string.tool_command
        ToolCallKind.SEARCH -> R.string.tool_search
        ToolCallKind.READ -> R.string.tool_read
        ToolCallKind.FETCH -> R.string.tool_fetch
        ToolCallKind.OTHER -> R.string.tool_other
    }

@StringRes
private fun toolStatusLabel(status: ToolCallStatus): Int =
    when (status) {
        ToolCallStatus.PENDING -> R.string.tool_pending
        ToolCallStatus.IN_PROGRESS -> R.string.tool_in_progress
        ToolCallStatus.COMPLETED -> R.string.tool_completed
        ToolCallStatus.FAILED -> R.string.tool_failed
        ToolCallStatus.UNKNOWN -> R.string.tool_unknown
    }

/**
 * A tool call as a card: an icon for its kind, what it acts on, and its status. Tapping the header
 * shows the output. While an approval for the call is open, the card carries it inline.
 *
 * @param expanded whether the output shows. The screen keeps it, so it survives recomposition.
 * @param answerBelow shows the approval without its options, because the half-folded bottom pane
 *   already carries them. The same buttons never show twice on one screen.
 * @param onShowChange opens the change to the file an edit card names, or null to offer no link.
 * @param grouped draws the card as a bare row, for a step inside [StepsCard], which carries the border.
 * @param onAnswerQuestions sends the answers to a set of questions the approval asks.
 */
@Composable
fun ToolCard(
    tool: TimelineItem.Tool,
    expanded: Boolean,
    onToggle: () -> Unit,
    answering: Boolean,
    onAnswer: (optionId: String) -> Unit,
    modifier: Modifier = Modifier,
    answerBelow: Boolean = false,
    onShowChange: ((path: String) -> Unit)? = null,
    grouped: Boolean = false,
    onAnswerQuestions: (answers: Map<String, String>) -> Unit = {},
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val approval = tool.approval
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = if (grouped) RectangleShape else MaterialTheme.shapes.medium,
        color = colors.surface,
        border =
            if (grouped) {
                null
            } else {
                BorderStroke(
                    spacing.hairline,
                    if (approval !=
                        null
                    ) {
                        colors.needsYou
                    } else {
                        colors.border
                    },
                )
            },
    ) {
        Column(modifier = Modifier.animateContentSize()) {
            ToolCardHeader(tool, expanded, onToggle)
            if (expanded) {
                HorizontalDivider(color = colors.border, thickness = spacing.hairline)
                onShowChange?.let { ShowChangeLink(tool, it) }
                ToolOutput(tool.output)
            }
            if (approval != null) {
                HorizontalDivider(color = colors.border, thickness = spacing.hairline)
                Column(
                    modifier = Modifier.padding(spacing.smallMedium),
                    verticalArrangement = Arrangement.spacedBy(spacing.small),
                ) {
                    Text(
                        text =
                            stringResource(
                                if (answerBelow) R.string.approval_label_answer_below else R.string.approval_label,
                            ),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.needsYou,
                    )
                    // A set of questions shows each question in turn, so the request line would repeat the first.
                    if (answerBelow || !approval.answersAsSet) ApprovalRequestText(approval)
                    if (!answerBelow) ApprovalAnswers(approval, answering, onAnswer, onAnswerQuestions)
                }
            }
        }
    }
}

/**
 * What the tool printed, with its web links tappable. A tap goes through [SessionContent] to the classifier, so
 * a sign-in or a `localhost` link printed by a command opens the way it would from the Terminal. A long-press
 * copies the link.
 */
@Composable
private fun ToolOutput(output: String?) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val text = output ?: stringResource(R.string.tool_no_output)
    val linkStyles = TextLinkStyles(SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline))
    val linked =
        remember(text, linkStyles) {
            buildAnnotatedString {
                append(text)
                // Only the start is scanned: it runs on the main thread, and a sign-in or a dev server prints
                // its link early. findLinks is linear, so this bounds the work, not a worst case.
                for (range in findLinks(text.take(MAX_LINK_SCAN_CHARS))) {
                    addLink(LinkAnnotation.Url(text.substring(range), linkStyles), range.first, range.last + 1)
                }
            }
        }
    val laidOut = remember { LaidOut() }
    SessionContent {
        Text(
            text = linked,
            modifier =
                Modifier
                    .padding(horizontal = spacing.smallMedium, vertical = spacing.small)
                    .copyLinkOnLongPress(LocalLinkLongPress.current, laidOut)
                    .copyLinkActions(LocalLinkLongPress.current, linked),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = plexMono),
            color = colors.textSecondary,
            onTextLayout = { laidOut.result = it },
        )
    }
}

/** On an edit card, opens the change to the file it names. Shows nothing when the card names no file. */
@Composable
private fun ShowChangeLink(
    tool: TimelineItem.Tool,
    onShowChange: (path: String) -> Unit,
) {
    val path = remember(tool.kind, tool.inputSummary) { editTarget(tool.kind, tool.inputSummary) } ?: return
    TextButton(
        onClick = { onShowChange(path) },
        modifier = Modifier.heightIn(min = RafiqTheme.spacing.minTouchTarget),
    ) {
        Text(
            text = stringResource(R.string.tool_show_change, nameOf(path)),
            style = MaterialTheme.typography.labelLarge,
            color = RafiqTheme.colors.accent,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
    }
}

/** The tappable first line of a tool card: kind icon, summary, status and the expand chevron. */
@Composable
private fun ToolCardHeader(
    tool: TimelineItem.Tool,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val statusColor =
        when {
            tool.approval != null -> colors.needsYou
            tool.status == ToolCallStatus.FAILED -> colors.deletion
            tool.status == ToolCallStatus.COMPLETED || tool.status == ToolCallStatus.IN_PROGRESS -> colors.accent
            else -> colors.textMuted
        }
    val stateLabel = stringResource(if (expanded) R.string.tool_collapse else R.string.tool_expand)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = spacing.minTouchTarget)
                .clickable(role = Role.Button, onClickLabel = stateLabel, onClick = onToggle)
                .padding(horizontal = spacing.smallMedium, vertical = spacing.small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        Icon(
            painter = painterResource(toolIcon(tool.kind)),
            contentDescription = stringResource(toolLabel(tool.kind)),
            modifier = Modifier.size(spacing.icon),
            tint = if (tool.kind == ToolCallKind.EDIT) colors.accent else colors.textMuted,
        )
        Text(
            text = tool.inputSummary,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = plexMono),
            color = colors.textSecondary,
            maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(toolStatusLabel(tool.status)),
            style = MaterialTheme.typography.bodySmall,
            color = statusColor,
        )
        Icon(
            painter = painterResource(if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down),
            contentDescription = null,
            modifier = Modifier.size(spacing.icon),
            tint = colors.textMuted,
        )
    }
}

private const val MAX_LINK_SCAN_CHARS = 64 * 1024
