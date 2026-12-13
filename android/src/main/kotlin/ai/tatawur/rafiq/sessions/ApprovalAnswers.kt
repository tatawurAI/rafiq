package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * How you answer [approval]: a set of questions as one card you move through, anything else with one button per
 * option.
 *
 * @param onAnswer answers with one option, including skipping the questions.
 * @param onAnswerQuestions sends every answer of a set of questions together.
 * @param twoColumns lays option buttons out two to a row, for the half-folded bottom pane.
 */
@Composable
internal fun ApprovalAnswers(
    approval: ApprovalCard,
    answering: Boolean,
    onAnswer: (optionId: String) -> Unit,
    onAnswerQuestions: (answers: Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
    twoColumns: Boolean = false,
) {
    val questions = approval.questions
    if (approval.answersAsSet && questions != null) {
        val skip = approval.options.firstOrNull { it.kind == ApprovalOptionKind.DENY }
        QuestionSetCard(
            key = approval.id,
            questions = questions,
            answering = answering,
            onSend = onAnswerQuestions,
            onSkip = skip?.let { { onAnswer(it.id) } },
            modifier = modifier,
        )
    } else {
        ApprovalOptions(approval.options, answering, onAnswer, modifier, twoColumns)
    }
}
