package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.QuestionOption
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InlineChoicesTest {
    private fun card(questions: List<ApprovalQuestion>?) =
        ApprovalCard(
            id = "a1",
            sessionId = "s1",
            threadId = null,
            toolCallId = "t1",
            description = "Which colour?",
            options =
                listOf(
                    ApprovalOption("answer:0", ApprovalOptionKind.ALLOW_ONCE, "Red"),
                    ApprovalOption("deny", ApprovalOptionKind.DENY, "Skip the question"),
                ),
            expiresAtMs = null,
            questions = questions,
        )

    // A question's first answer is an allow option, so the session row would have answered "Red" for "Approve".
    @Test
    fun a_question_is_never_answered_from_the_session_row() {
        val question = ApprovalQuestion("Which colour?", options = listOf(QuestionOption("Red")))

        assertFalse(InlineChoices.of(card(listOf(question))).canAnswerInline)
        assertTrue(InlineChoices.of(card(null)).canAnswerInline)
    }
}
