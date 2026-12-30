package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.api.SessionSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * Tops up the cached history of the sessions you are most likely to open next, before you open them, so the view's
 * own request at open finds little or nothing new (ADR 0022). After each list answer it takes the [limit] most
 * recently updated sessions, and for each one the app has cached before whose summary's `last_seq` is ahead of the
 * cache, it loads the missing history, one session at a time. A session the app has never cached is left alone: its
 * whole history comes when you open it, not in the background.
 *
 * A session with a kept fold is compared with it in memory, so an answer with nothing new does no IO at all. A
 * session with no kept fold is compared with the cache's highest `seq`, and its history is only cached, not folded:
 * folding a whole history the app may never show would hold it all in memory.
 *
 * It is quiet: a failure changes nothing on screen, and an error from the cache, such as a full disk, is a failure
 * like any other, passed to [onFailed] for the log. A session whose load failed, or moved nothing, waits before it is
 * tried again, twice as long after each failure, up to ten minutes. A session your server does not know now answers
 * a failure like any other. Only a 404 that says the route itself is missing counts as [Loaded.NOT_FOUND]: when two
 * sessions answer that and none has ever loaded since [reset], the bridge is taken to predate the route, and nothing
 * is tried again until [reset]. A session whose view is open is left to that view.
 *
 * @param load loads the history of a session after the given `seq`, using its kept fold when it has one.
 * @param nowMs the wall clock in milliseconds since the Unix epoch.
 * @param firstWaitMs how long a session waits after its first failure.
 * @param onFailed called with each error a load threw, for the log.
 */
internal class BacklogPrefetcher(
    private val folds: SessionFolds,
    private val opening: OpenSessions,
    private val store: EventStore,
    private val load: suspend (sessionId: String, afterSeq: Long) -> Loaded,
    private val nowMs: () -> Long,
    private val firstWaitMs: Long,
    private val limit: Int = DEFAULT_LIMIT,
    private val onFailed: (SyncFailure) -> Unit = {},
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
     * crash the app, and nothing on screen depends on it, so it goes only to [onFailed].
     */
    @Suppress("TooGenericExceptionCaught") // See above: every error is a quiet failure.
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
            onFailed(SyncFailure.of(SyncFailure.Kind.BACKGROUND, sessionId, seq = null, failed))
            Loaded.INCOMPLETE
        }

    /**
     * The `seq` to load [sessionId] after, or null when it is open, waiting after a failure, never cached, or not
     * behind [lastSeq]. The kept fold is checked first, in memory, so a session with nothing new costs no query.
     */
    private suspend fun behindAt(
        sessionId: String,
        lastSeq: Long,
    ): Long? {
        val waiting = failures[sessionId]?.let { nowMs() < it.retryAtMs } == true
        val kept = folds.peek(sessionId)
        val skip = opening.isOpen(sessionId) || waiting || (kept != null && kept.lastSeq >= lastSeq)
        // A session never cached has nothing to top up: a first load is the view's, when you open it.
        return if (skip) null else (kept?.lastSeq ?: store.lastSeq(sessionId)).takeIf { it in 1..<lastSeq }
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

    /** 404 without a code of the route's own: the bridge has no such route. */
    NOT_FOUND,
}

/** The sessions whose view is open now. A session can be open in more than one view, as on two screens. */
internal class OpenSessions {
    private val counts = ConcurrentHashMap<String, Int>()
    private val total = MutableStateFlow(0)

    /** How many views are open, of any session. The background loads wait while it is above zero. */
    val views: StateFlow<Int> = total.asStateFlow()

    /** A view of [sessionId] opened. */
    fun enter(sessionId: String) {
        counts.merge(sessionId, 1, Int::plus)
        total.update { it + 1 }
    }

    /** A view of [sessionId] closed. */
    fun leave(sessionId: String) {
        var left = false
        counts.computeIfPresent(sessionId) { _, count ->
            left = true
            (count - 1).takeIf { it > 0 }
        }
        if (left) total.update { it - 1 }
    }

    /** True while any view of [sessionId] is open. */
    fun isOpen(sessionId: String): Boolean = counts.containsKey(sessionId)
}
