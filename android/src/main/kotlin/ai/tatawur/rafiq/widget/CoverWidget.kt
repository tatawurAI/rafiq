package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.ui.components.statusLabel
import ai.tatawur.rafiq.ui.theme.RafiqSpacing
import ai.tatawur.rafiq.ui.theme.darkRafiqColors
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.preview.ExperimentalGlancePreviewApi
import androidx.glance.preview.Preview
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider

/**
 * The cover-screen widget (issue #18): one card per session, for triage with the phone closed. It draws
 * [CoverScreen.shown], which is [CoverView.Locked] whenever the phone is locked.
 */
class CoverWidget : GlanceAppWidget() {
    override suspend fun provideGlance(
        context: Context,
        id: GlanceId,
    ) {
        val screen = CoverScreen.of(context)
        screen.recompute()
        provideContent {
            val view by screen.shown.collectAsState()
            CoverContent(view)
        }
    }
}

private val spacing = RafiqSpacing()

// Glance draws RemoteViews, outside RafiqTheme, so the widget takes the same tokens straight from the theme.
private object CoverColors {
    val ground = ColorProvider(darkRafiqColors.ground)
    val surface = ColorProvider(darkRafiqColors.surface)
    val border = ColorProvider(darkRafiqColors.borderStrong)
    val text = ColorProvider(darkRafiqColors.text)
    val muted = ColorProvider(darkRafiqColors.textMuted)
    val accent = ColorProvider(darkRafiqColors.accent)
    val needsYou = ColorProvider(darkRafiqColors.needsYou)
    val deletion = ColorProvider(darkRafiqColors.deletion)
}

/** The Glance action for [action]: Deny runs in place, everything else goes through [CoverGateActivity]. */
private fun glanceAction(
    context: Context,
    action: CoverAction,
): Action =
    if (action is CoverAction.Deny) {
        actionRunCallback<CoverDenyCallback>(
            actionParametersOf(
                CoverDenyCallback.SESSION to action.sessionId,
                CoverDenyCallback.APPROVAL to action.approvalId,
                CoverDenyCallback.OPTION to action.optionId,
            ),
        )
    } else {
        actionStartActivity(CoverGateActivity.intent(context, action))
    }

@Composable
internal fun CoverContent(view: CoverView) {
    val context = LocalContext.current
    Box(
        modifier =
            GlanceModifier
                .fillMaxSize()
                .background(CoverColors.ground)
                .padding(spacing.small),
    ) {
        when (view) {
            CoverView.NotPaired -> {
                Message(context.getString(R.string.cover_not_paired), CoverAction.Unlock)
            }

            is CoverView.Locked -> {
                val text = if (view.needsYou) R.string.push_public_text else R.string.cover_locked_quiet
                Message(context.getString(text), CoverAction.Unlock)
            }

            CoverView.Empty -> {
                Message(context.getString(R.string.cover_empty), CoverAction.Unlock)
            }

            is CoverView.Cards -> {
                Cards(view)
            }
        }
    }
}

/** One line in the middle of the widget. Tapping it asks for the unlock, then shows the cards. */
@Composable
private fun Message(
    text: String,
    onTap: CoverAction,
) {
    val context = LocalContext.current
    Box(
        modifier = GlanceModifier.fillMaxSize().clickable(glanceAction(context, onTap)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TextStyle(color = CoverColors.text, fontSize = 16.sp))
    }
}

@Composable
private fun Cards(view: CoverView.Cards) {
    val context = LocalContext.current
    LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
        items(view.cards, itemId = { it.sessionId.hashCode().toLong() }) { card ->
            Column(modifier = GlanceModifier.fillMaxWidth().padding(bottom = spacing.small)) {
                Card(card)
            }
        }
        if (view.more > 0) {
            item {
                Text(
                    context.resources.getQuantityString(R.plurals.cover_more, view.more, view.more),
                    modifier =
                        GlanceModifier
                            .fillMaxWidth()
                            .padding(spacing.small)
                            .clickable(glanceAction(context, CoverAction.Unlock)),
                    style = TextStyle(color = CoverColors.muted, fontSize = 13.sp),
                )
            }
        }
    }
}

@Composable
private fun Card(card: CoverCard) {
    val context = LocalContext.current
    Column(
        modifier =
            GlanceModifier
                .fillMaxWidth()
                .background(CoverColors.surface)
                .cornerRadius(spacing.smallMedium)
                .padding(spacing.smallMedium)
                .clickable(glanceAction(context, CoverAction.Open(card.sessionId))),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = GlanceModifier.fillMaxWidth()) {
            Text(
                card.label,
                modifier = GlanceModifier.defaultWeight(),
                style =
                    TextStyle(
                        color = CoverColors.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                maxLines = 1,
            )
            Text(
                context.getString(statusLabel(card.status)),
                style = TextStyle(color = statusColor(card.status), fontSize = 12.sp),
                maxLines = 1,
            )
        }
        card.lastLine?.let {
            Text(it, style = TextStyle(color = CoverColors.muted, fontSize = 13.sp), maxLines = 2)
        }
        card.approval?.let { ApprovalPart(card, it) }
        if (card.canReply) Replies(card)
        card.note?.let {
            Text(
                noteText(context, it),
                style = TextStyle(color = CoverColors.muted, fontSize = 12.sp),
            )
        }
    }
}

@Composable
private fun ApprovalPart(
    card: CoverCard,
    approval: CoverApproval,
) {
    val context = LocalContext.current
    Spacer(GlanceModifier.height(spacing.small))
    Text(
        approval.firstLine,
        style = TextStyle(color = CoverColors.needsYou, fontSize = 13.sp),
        maxLines = 2,
    )
    if (approval.lineCount > 1) {
        val lines =
            context.resources.getQuantityString(
                R.plurals.cover_approval_lines,
                approval.lineCount,
                approval.lineCount,
            )
        Text(lines, style = TextStyle(color = CoverColors.muted, fontSize = 12.sp))
    }
    if (card.moreApprovals > 0) {
        val more =
            context.resources.getQuantityString(
                R.plurals.cover_more_approvals,
                card.moreApprovals,
                card.moreApprovals,
            )
        Text(more, style = TextStyle(color = CoverColors.muted, fontSize = 12.sp))
    }
    Spacer(GlanceModifier.height(spacing.small))
    Row(modifier = GlanceModifier.fillMaxWidth()) {
        approval.denyOptionId?.let { option ->
            Chip(
                label = context.getString(R.string.push_action_deny),
                action = CoverAction.Deny(card.sessionId, approval.approvalId, option),
                textColor = CoverColors.deletion,
                modifier = GlanceModifier.defaultWeight(),
            )
        }
        if (approval.denyOptionId != null && approval.canApprove) Spacer(GlanceModifier.width(spacing.small))
        if (approval.canApprove) {
            Chip(
                label = context.getString(R.string.push_action_approve),
                action = CoverAction.Approve(card.sessionId, approval.approvalId),
                textColor = CoverColors.accent,
                modifier = GlanceModifier.defaultWeight(),
            )
        }
    }
}

@Composable
private fun Replies(card: CoverCard) {
    val context = LocalContext.current
    val replies = listOf(R.string.quick_reply_yes, R.string.quick_reply_tests).map(context::getString)
    Spacer(GlanceModifier.height(spacing.small))
    Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        replies.forEach { text ->
            Chip(
                label = text,
                action = CoverAction.QuickReply(card.sessionId, text),
                textColor = CoverColors.text,
                modifier = GlanceModifier.defaultWeight(),
            )
            Spacer(GlanceModifier.width(spacing.small))
        }
        Box(
            modifier =
                GlanceModifier
                    .size(spacing.minTouchTarget)
                    .background(CoverColors.border)
                    .cornerRadius(spacing.minTouchTarget / 2)
                    .clickable(glanceAction(context, CoverAction.Voice(card.sessionId)))
                    .semantics { contentDescription = context.getString(R.string.cover_voice) },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_mic),
                contentDescription = null,
                modifier = GlanceModifier.size(spacing.icon),
                colorFilter = ColorFilter.tint(CoverColors.text),
            )
        }
    }
}

/** A rounded button at least [RafiqSpacing.minTouchTarget] high. */
@Composable
private fun Chip(
    label: String,
    action: CoverAction,
    textColor: ColorProvider,
    modifier: GlanceModifier = GlanceModifier,
) {
    val context = LocalContext.current
    Box(
        modifier =
            modifier
                .height(spacing.minTouchTarget)
                .background(CoverColors.border)
                .cornerRadius(spacing.minTouchTarget / 2)
                .clickable(glanceAction(context, action)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = TextStyle(color = textColor, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

private fun statusColor(status: AgentState): ColorProvider =
    when (status) {
        AgentState.WORKING -> CoverColors.accent
        AgentState.WAITING_ON_YOU -> CoverColors.needsYou
        AgentState.ERROR -> CoverColors.deletion
        AgentState.DONE, AgentState.UNKNOWN -> CoverColors.muted
    }

private fun noteText(
    context: Context,
    note: CoverNote,
): String =
    context.getString(
        when (note) {
            CoverNote.SENT -> R.string.push_result_sent
            CoverNote.ALREADY_ANSWERED -> R.string.push_result_already_answered
            CoverNote.BUSY -> R.string.cover_note_busy
            CoverNote.UNREACHABLE -> R.string.cover_note_unreachable
            CoverNote.FAILED -> R.string.cover_note_failed
        },
    )
