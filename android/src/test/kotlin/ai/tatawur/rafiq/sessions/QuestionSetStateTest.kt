package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.QuestionOption
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuestionSetStateTest {
    private fun question(
        text: String,
        vararg labels: String,
        multi: Boolean = false,
    ) = ApprovalQuestion(text, options = labels.map { QuestionOption(it) }, multiSelect = multi)

    private val colour = question("Which colour?", "Red", "Blue")
    private val size = question("Which size?", "S", "L")
    private val parts = question("Which parts?", "A", "B", "C", multi = true)
    private val set = listOf(colour, size, parts)

    // Seen on the phone: questions came one at a time, with no way back to change an earlier answer.
    @Test
    fun you_can_go_back_change_an_answer_and_keep_the_others() {
        var state = QuestionSetState().choose(set, "Red").choose(set, "L")
        assertEquals(2, state.step)

        state = state.back().back().choose(set, "Blue")

        assertEquals(mapOf("Which colour?" to listOf("Blue"), "Which size?" to listOf("L")), state.answers)
        assertEquals(2, state.step, "it moves on to the one question still open")
    }

    @Test
    fun a_single_choice_moves_on_and_the_last_answer_opens_the_review() {
        val state =
            QuestionSetState()
                .goTo(set, 2)
                .toggle(set, "C")
                .toggle(set, "A")
                .next(set)
        assertEquals(0, state.step, "the first open question comes back round")

        val done = state.choose(set, "Red").choose(set, "S")

        assertTrue(done.onReview(set))
        assertTrue(done.canSend(set))
        assertEquals(
            mapOf("Which colour?" to "Red", "Which size?" to "S", "Which parts?" to "A, C"),
            done.results(set),
            "multiple picks keep the options' order",
        )
    }

    @Test
    fun a_multiple_choice_stays_until_next_and_next_needs_an_answer() {
        val state = QuestionSetState().goTo(set, 2)
        assertFalse(state.canGoNext(set))
        assertEquals(state, state.next(set))

        val picked = state.toggle(set, "B")
        assertEquals(2, picked.step)
        assertEquals(state, picked.toggle(set, "B"), "picking it again takes it away")
    }

    @Test
    fun nothing_can_be_sent_while_a_question_has_no_answer() {
        val state = QuestionSetState().choose(set, "Red").goTo(set, set.size)

        assertTrue(state.onReview(set))
        assertFalse(state.canSend(set))
    }
}
