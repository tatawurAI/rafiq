package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.protocol.ApprovalQuestion
import androidx.compose.runtime.saveable.Saver

/**
 * Where you are in a set of questions and what you have picked so far. Nothing is sent until [results] goes out
 * from the review, so you can move back and forth and change any answer first.
 *
 * @property step the question on show, counted from 0, or the number of questions for the review.
 * @property answers the labels picked for each question, by question text.
 */
internal data class QuestionSetState(
    val step: Int = 0,
    val answers: Map<String, List<String>> = emptyMap(),
) {
    fun answered(question: ApprovalQuestion): Boolean = answers[question.question].orEmpty().isNotEmpty()

    fun picked(question: ApprovalQuestion): List<String> = answers[question.question].orEmpty()

    /** A single choice is the answer, and the set moves on to the next question still without one. */
    fun choose(
        questions: List<ApprovalQuestion>,
        label: String,
    ): QuestionSetState {
        val question = questions.getOrNull(step) ?: return this
        val next = copy(answers = answers + (question.question to listOf(label)))
        return next.copy(step = next.after(questions, step))
    }

    /** A multiple choice adds or takes away [label], and stays on the question. */
    fun toggle(
        questions: List<ApprovalQuestion>,
        label: String,
    ): QuestionSetState {
        val question = questions.getOrNull(step) ?: return this
        val now = picked(question)
        val changed = if (label in now) now - label else now + label
        // Kept in the question's own order, so the answer reads the way the options do.
        val ordered = question.options.map { it.label }.filter { it in changed }
        return copy(
            answers =
                if (ordered.isEmpty()) {
                    answers - question.question
                } else {
                    answers +
                        (question.question to ordered)
                },
        )
    }

    fun canGoNext(questions: List<ApprovalQuestion>): Boolean = questions.getOrNull(step)?.let(::answered) == true

    fun next(questions: List<ApprovalQuestion>): QuestionSetState =
        if (canGoNext(questions)) copy(step = after(questions, step)) else this

    fun back(): QuestionSetState = copy(step = (step - 1).coerceAtLeast(0))

    fun goTo(
        questions: List<ApprovalQuestion>,
        to: Int,
    ): QuestionSetState = copy(step = to.coerceIn(0, questions.size))

    fun canSend(questions: List<ApprovalQuestion>): Boolean = questions.isNotEmpty() && questions.all(::answered)

    /** The first question after [from] still without an answer, then any before it, else the review. */
    private fun after(
        questions: List<ApprovalQuestion>,
        from: Int,
    ): Int {
        val open = questions.indices.filter { !answered(questions[it]) }
        return open.firstOrNull { it > from } ?: open.firstOrNull() ?: questions.size
    }

    companion object {
        /** Keeps the place and the answers through a rotation, a fold or the process going away. */
        val saver: Saver<QuestionSetState, Any> =
            Saver(
                save = { state ->
                    arrayListOf<Any>(state.step) + state.answers.flatMap { (q, labels) -> listOf(q, ArrayList(labels)) }
                },
                restore = { saved ->
                    val list = saved as List<*>
                    val pairs =
                        list.drop(1).chunked(2).associate { (q, labels) ->
                            q as String to (labels as List<*>).map { it as String }
                        }
                    QuestionSetState(list.first() as Int, pairs)
                },
            )
    }
}

/** True when the set shows the review, after every question. */
internal fun QuestionSetState.onReview(questions: List<ApprovalQuestion>): Boolean = step >= questions.size

/** Every answer as Claude Code takes it: the label, or the labels joined by ", " for a multiple choice. */
internal fun QuestionSetState.results(questions: List<ApprovalQuestion>): Map<String, String> =
    questions.associate { it.question to picked(it).joinToString(", ") }
