package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.QuestionOption
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Questions from the agent as one set, after the question card of the Emergent Matter UI kit. You move through
 * them one at a time: a single choice moves on when you pick it, Back and the step dots take you to any question,
 * and a review lists every answer before one Send. Nothing goes to the agent before Send.
 *
 * @param key the approval's id, which keeps your place and your answers through a rotation or a fold.
 * @param answering true while the answers are on their way. Every control is off until the card goes.
 */
@Composable
internal fun QuestionSetCard(
    key: String,
    questions: List<ApprovalQuestion>,
    answering: Boolean,
    onSend: (answers: Map<String, String>) -> Unit,
    onSkip: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var state by rememberSaveable(key, stateSaver = QuestionSetState.saver) { mutableStateOf(QuestionSetState()) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small)) {
        StepDots(questions, state, enabled = !answering) { state = state.goTo(questions, it) }
        val question = questions.getOrNull(state.step)
        if (question == null) {
            Review(questions, state, answering, onGo = { state = state.goTo(questions, it) }, onBack = {
                state =
                    state.back()
            }) {
                onSend(state.results(questions))
            }
        } else {
            QuestionStep(
                question = question,
                picked = state.picked(question),
                enabled = !answering,
                onPick = { label ->
                    state = if (question.multiSelect) state.toggle(questions, label) else state.choose(questions, label)
                },
            )
            StepButtons(
                canGoBack = state.step > 0,
                canGoNext = state.canGoNext(questions),
                enabled = !answering,
                onBack = { state = state.back() },
                onNext = { state = state.next(questions) },
            )
        }
        if (onSkip != null) {
            val canSkip = !answering && !LocalCatchingUp.current
            TextButton(
                onClick = onSkip,
                enabled = canSkip,
                modifier = Modifier.heightIn(min = RafiqTheme.spacing.minTouchTarget),
            ) {
                Text(stringResource(R.string.question_skip), color = forState(RafiqTheme.colors.textMuted, canSkip))
            }
        }
        if (answering) {
            Text(
                stringResource(R.string.approval_sending),
                style = MaterialTheme.typography.bodySmall,
                color = RafiqTheme.colors.textMuted,
            )
        }
    }
}

/** "Question 2 of 4", or "Review your answers", and one dot per question you can tap to go to it. */
@Composable
private fun StepDots(
    questions: List<ApprovalQuestion>,
    state: QuestionSetState,
    enabled: Boolean,
    onGo: (Int) -> Unit,
) {
    val colors = RafiqTheme.colors
    val header = questions.getOrNull(state.step)?.header
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        Text(
            text =
                if (state.onReview(questions)) {
                    stringResource(R.string.question_review)
                } else {
                    stringResource(R.string.question_step, state.step + 1, questions.size)
                },
            style = MaterialTheme.typography.labelMedium,
            color = colors.needsYou,
        )
        if (!header.isNullOrBlank()) {
            Text(header, style = MaterialTheme.typography.labelMedium, color = colors.textMuted, maxLines = 1)
        }
    }
    Row {
        for (index in 0..questions.size) {
            val answered = questions.getOrNull(index)?.let(state::answered) ?: state.canSend(questions)
            StepDot(index, questions.size, answered, current = index == state.step, enabled) { onGo(index) }
        }
    }
}

/** One step: filled once answered, ringed while on show. The last one is the review. */
@Composable
private fun StepDot(
    index: Int,
    count: Int,
    answered: Boolean,
    current: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = RafiqTheme.colors
    val label =
        when {
            index == count -> stringResource(R.string.question_review)
            answered -> stringResource(R.string.question_dot_answered, index + 1)
            else -> stringResource(R.string.question_dot, index + 1)
        }
    Box(
        modifier =
            Modifier
                .size(RafiqTheme.spacing.minTouchTarget)
                .clickable(enabled = enabled, role = Role.Tab, onClick = onClick)
                .semantics {
                    contentDescription = label
                    selected = current
                },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(if (current) DOT_CURRENT else DOT)
                .background(if (answered) colors.accent else colors.surface, CircleShape)
                .border(
                    RafiqTheme.spacing.hairline,
                    if (current) {
                        colors.needsYou
                    } else if (answered) {
                        colors.accent
                    } else {
                        colors.borderStrong
                    },
                    CircleShape,
                ),
        )
    }
}

/** The question on show and its options. A picked option carries the accent. */
@Composable
private fun QuestionStep(
    question: ApprovalQuestion,
    picked: List<String>,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    Text(question.question, style = MaterialTheme.typography.bodyLarge, color = RafiqTheme.colors.text)
    if (question.multiSelect) {
        Text(
            stringResource(R.string.question_multi_hint),
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.textMuted,
        )
    }
    question.options.forEach { option -> OptionRow(option, option.label in picked, enabled) { onPick(option.label) } }
}

@Composable
private fun OptionRow(
    option: QuestionOption,
    picked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = RafiqTheme.colors
    val spacing = RafiqTheme.spacing
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = spacing.largeTouchTarget)
                .semantics { selected = picked },
        shape = MaterialTheme.shapes.small,
        color = if (picked) colors.accent.copy(alpha = PICKED_TINT) else colors.surface,
        border =
            BorderStroke(
                if (picked) PICKED_BORDER else spacing.hairline,
                if (picked) colors.accent else colors.borderStrong,
            ),
        onClick = onClick,
        enabled = enabled,
    ) {
        Column(Modifier.padding(horizontal = spacing.smallMedium, vertical = spacing.small)) {
            Text(option.label, style = MaterialTheme.typography.labelLarge, color = forState(colors.text, enabled))
            option.description?.takeIf(String::isNotBlank)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = forState(colors.textSecondary, enabled))
            }
        }
    }
}

@Composable
private fun StepButtons(
    canGoBack: Boolean,
    canGoNext: Boolean,
    enabled: Boolean,
    onBack: () -> Unit,
    onNext: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing.small)) {
        OutlinedButton(
            onClick = onBack,
            enabled = enabled && canGoBack,
            modifier = Modifier.weight(1f).heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
            border = actionBorder(enabled && canGoBack),
        ) { Text(stringResource(R.string.question_back), color = RafiqTheme.colors.actionLabel(enabled && canGoBack)) }
        OutlinedButton(
            onClick = onNext,
            enabled = enabled && canGoNext,
            modifier = Modifier.weight(1f).heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
            border = actionBorder(enabled && canGoNext),
        ) { Text(stringResource(R.string.question_next), color = RafiqTheme.colors.actionLabel(enabled && canGoNext)) }
    }
}

/** Every answer, each one a way back to its question, and one Send for them all. */
@Composable
private fun Review(
    questions: List<ApprovalQuestion>,
    state: QuestionSetState,
    answering: Boolean,
    onGo: (Int) -> Unit,
    onBack: () -> Unit,
    onSend: () -> Unit,
) {
    val colors = RafiqTheme.colors
    val spacing = RafiqTheme.spacing
    questions.forEachIndexed { index, question ->
        val answer = state.picked(question).joinToString(", ")
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = spacing.minTouchTarget)
                    .clickable(enabled = !answering, role = Role.Button) { onGo(index) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    question.header?.takeIf(String::isNotBlank) ?: question.question,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    answer.ifEmpty { stringResource(R.string.question_not_answered) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (answer.isEmpty()) colors.deletion else colors.text,
                )
            }
            Text(
                stringResource(R.string.question_change),
                style = MaterialTheme.typography.labelMedium,
                color = colors.accent,
            )
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing.small)) {
        OutlinedButton(
            onClick = onBack,
            enabled = !answering,
            modifier = Modifier.heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
            border = actionBorder(!answering),
        ) { Text(stringResource(R.string.question_back), color = colors.actionLabel(!answering)) }
        Button(
            onClick = onSend,
            // Your picks stay yours to change, but a chat that may be behind your server sends none (ADR 0025).
            enabled = !answering && !LocalCatchingUp.current && state.canSend(questions),
            modifier = Modifier.weight(1f).heightIn(min = spacing.minTouchTarget),
            shape = MaterialTheme.shapes.small,
        ) { Text(stringResource(R.string.question_send, questions.count(state::answered))) }
    }
}

private val DOT = 10.dp
private val DOT_CURRENT = 14.dp
private val PICKED_BORDER = 2.dp
private const val PICKED_TINT = 0.14f
