package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.api.SessionSummary
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads the history of the sessions you are most likely to open next, before you open them, so the view's own
 * request at open finds little or nothing new (ADR 0022). After each list answer it takes the [limit] most recently
 * updated sessions, and for each one whose summary's `last_seq` is ahead of what the app has, it loads the missing
 * history, one session at a time.
 *
 * A session with a kept fold is compared with it in memory, so an answer with nothing new does no IO at all. A
 * session with no kept fold is compared with the cache's highest `seq`, and its history is only cached, not folded:
 * folding a whole history the app may never show would hold it all in memory.
 *
 * It is quiet: a failure changes nothing on screen. A session whose load failed, or moved nothing, waits before it is
 * tried again, twice as long after each failure. A session that answers 404, as on a bridge from before the route,
 * is not tried again until [reset]. A session whose view is open is left to that view.
 *
 * @param load loads the history of a session after the given `seq`, using its kept fold when it has one.
 * @param nowMs the wall clock in milliseconds since the Unix epoch.
 * @param firstWaitMs how long a session waits after its first failure.
 */
internal class BacklogPrefetcher(
    private val folds: SessionFolds,
    private val opening: OpenSessions,
    private val store: EventStore,
    private val load: suspend (sessionId: String, afterSeq: Long) -> Loaded,
    private val nowMs: () -> Long,
    private val firstWaitMs: Long,
    private val limit: Int = DEFAULT_LIMIT,
) {
    private val failures = ConcurrentHashMap<String, Failure>()

    /** Brings the most recently updated of [summaries] up to date. Returns when all of them have been tried. */
    suspend fun prefetch(summaries: List<SessionSummary>) {
        summaries
            .sortedByDescending { it.session.updatedAtMs }
            .take(limit)
            .forEach { summary -> prefetchOne(summary.session.id, summary.lastSeq) }
    }

    /** Forgets every failure, for a new pairing. */
    fun reset() = failures.clear()

    private suspend fun prefetchOne(
        sessionId: String,
        lastSeq: Long,
    ) {
        val afterSeq = behindAt(sessionId, lastSeq) ?: return
        val loaded =
            folds.inBackground(sessionId) {
                if (opening.isOpen(sessionId)) null else load(sessionId, afterSeq)
            } ?: return
        when (loaded) {
            Loaded.COMPLETE -> failures.remove(sessionId)
            Loaded.NO_ROUTE -> failures[sessionId] = Failure(count = 1, retryAtMs = Long.MAX_VALUE)
            Loaded.INCOMPLETE -> failures.compute(sessionId) { _, failure -> failure.next() }
        }
    }

    /**
     * The `seq` to load [sessionId] after, or null when it is open, waiting after a failure, or not behind [lastSeq].
     * The kept fold is checked first, in memory, so a session with nothing new costs no query.
     */
    private suspend fun behindAt(
        sessionId: String,
        lastSeq: Long,
    ): Long? {
        val waiting = failures[sessionId]?.let { nowMs() < it.retryAtMs } == true
        val kept = folds.peek(sessionId)
        val skip = opening.isOpen(sessionId) || waiting || (kept != null && kept.lastSeq >= lastSeq)
        return if (skip) null else (kept?.lastSeq ?: store.lastSeq(sessionId)).takeIf { it < lastSeq }
    }

    private fun Failure?.next(): Failure {
        val count = (this?.count ?: 0) + 1
        val waitMs = (firstWaitMs shl (count - 1).coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(LONGEST_WAIT_MS)
        return Failure(count, nowMs() + waitMs)
    }

    /** How a session's loads have failed: [count] times in a row, so it waits until [retryAtMs]. */
    private data class Failure(
        val count: Int,
        val retryAtMs: Long,
    )

    private companion object {
        const val DEFAULT_LIMIT = 5
        const val MAX_DOUBLINGS = 10
        const val LONGEST_WAIT_MS = 10 * 60 * 1000L
    }
}

/** How a load of a session's history ended. */
internal enum class Loaded {
    /** The app has everything your server had. */
    COMPLETE,

    /** Part or none of it: the bridge could not be reached, failed, or sent something the fold cannot continue. */
    INCOMPLETE,

    /** The bridge has no such route or no such session: 404. */
    NO_ROUTE,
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
