package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.api.SessionSummary
import kotlinx.coroutines.CancellationException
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
 * It is quiet: a failure changes nothing on screen, and an error from the cache, such as a full disk, is a failure
 * like any other. A session whose load failed, or moved nothing, waits before it is tried again, twice as long after
 * each failure. A 404 is a failure too, because it can mean only that one session is out of sight for now. When two
 * sessions answer 404 and none has ever loaded since [reset], the bridge is taken to predate the route, and nothing is
 * tried again until [reset]. A session whose view is open is left to that view.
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

    // Sessions that answered 404 since the last load that worked, and whether any load has worked since reset.
    private val notFound = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var routeSeen = false

    @Volatile private var noRoute = false

    /** Brings the most recently updated of [summaries] up to date. Returns when all of them have been tried. */
    suspend fun prefetch(summaries: List<SessionSummary>) {
        summaries
            .sortedByDescending { it.session.updatedAtMs }
            .take(limit)
            .forEach { summary -> prefetchOne(summary.session.id, summary.lastSeq) }
    }

    /** Forgets every failure, for a new pairing. */
    fun reset() {
        failures.clear()
        notFound.clear()
        routeSeen = false
        noRoute = false
    }

    private suspend fun prefetchOne(
        sessionId: String,
        lastSeq: Long,
    ) {
        if (noRoute) return
        when (tryLoad(sessionId, lastSeq)) {
            null -> {
                Unit
            }

            Loaded.COMPLETE -> {
                failures.remove(sessionId)
                notFound.clear()
                routeSeen = true
            }

            Loaded.NOT_FOUND -> {
                notFound += sessionId
                noRoute = !routeSeen && notFound.size >= SESSIONS_FOR_NO_ROUTE
                failures.compute(sessionId) { _, failure -> failure.next() }
            }

            Loaded.INCOMPLETE -> {
                failures.compute(sessionId) { _, failure -> failure.next() }
            }
        }
    }

    /**
     * Loads [sessionId] if it is behind [lastSeq], or returns null when it was not loaded. Whatever the cache or the
     * link throws, such as a full disk, is a failure like any other and the next try waits: a quiet load must never
     * crash the app, and nothing on screen depends on it, so there is nothing to report.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // See above: every error is a quiet failure.
    private suspend fun tryLoad(
        sessionId: String,
        lastSeq: Long,
    ): Loaded? =
        try {
            behindAt(sessionId, lastSeq)?.let { afterSeq ->
                folds.inBackground(sessionId) {
                    if (opening.isOpen(sessionId)) null else load(sessionId, afterSeq)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            Loaded.INCOMPLETE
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

        // A 404 from one session can mean it is out of sight for now. From two, with none loaded, the route is missing.
        const val SESSIONS_FOR_NO_ROUTE = 2
    }
}

/** How a load of a session's history ended. */
internal enum class Loaded {
    /** The app has everything your server had. */
    COMPLETE,

    /** Part or none of it: the bridge could not be reached, failed, or sent something the fold cannot continue. */
    INCOMPLETE,

    /** 404: the bridge has no such route, or the session is not one it can show now. */
    NOT_FOUND,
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
