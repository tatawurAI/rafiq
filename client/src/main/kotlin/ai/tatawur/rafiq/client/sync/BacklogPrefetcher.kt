package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.api.SessionSummary
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads the history of the sessions you are most likely to open next, before you open them (ADR 0022). After each
 * list poll it takes the [limit] most recently updated sessions, and for each one whose summary's `last_seq` is
 * ahead of its kept fold, it loads the missing history as the session's view would, one session at a time. Opening
 * one of them then finds its fold current and shows it at once.
 *
 * It is quiet: a failure changes nothing on screen, and the next poll tries again. It skips a session whose view is
 * open, since that view loads its own history and keeps its fold current over its socket.
 *
 * @param load loads the history of one session after the given fold, and returns once it is cached and folded.
 */
internal class BacklogPrefetcher(
    private val folds: SessionFolds,
    private val opening: OpenSessions,
    private val load: suspend (SessionScreenState) -> Unit,
    private val limit: Int = DEFAULT_LIMIT,
) {
    /** Brings the most recently updated of [summaries] up to date. Returns when all of them have been tried. */
    suspend fun prefetch(summaries: List<SessionSummary>) {
        summaries
            .sortedByDescending { it.session.updatedAtMs }
            .take(limit)
            .forEach { summary ->
                val sessionId = summary.session.id
                if (opening.isOpen(sessionId)) return@forEach
                folds.loading(sessionId) {
                    // The view may have opened while this waited its turn.
                    if (opening.isOpen(sessionId)) return@loading
                    val start = folds.current(sessionId)
                    if (start.lastSeq < summary.lastSeq) load(start)
                }
            }
    }

    private companion object {
        const val DEFAULT_LIMIT = 5
    }
}

/** The sessions whose view is open now. A session can be open in more than one view, as on two screens. */
internal class OpenSessions {
    private val counts = ConcurrentHashMap<String, Int>()

    /** A view of [sessionId] opened. */
    fun enter(sessionId: String) {
        counts.merge(sessionId, 1, Int::plus)
    }

    /** A view of [sessionId] closed. */
    fun leave(sessionId: String) {
        counts.computeIfPresent(sessionId) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    /** True while any view of [sessionId] is open. */
    fun isOpen(sessionId: String): Boolean = counts.containsKey(sessionId)
}
