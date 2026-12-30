package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog

/**
 * Loads a session's history with `GET /sessions/{id}/events` (ADR 0020), for the view's load at open and for the
 * background loads (ADR 0022). Every answer is cached before anything sees it.
 *
 * @param pairing the `baseUrl` of the server paired now, which the folds it keeps are stamped with.
 * @param onApplied called with each event once it is cached, for debug logging.
 * @param noting called with each answer of a load that is not quiet, so the link state can follow a refused token.
 */
internal class HistoryLoader(
    private val api: BridgeApi,
    private val store: EventStore,
    private val folds: SessionFolds,
    private val pairing: () -> String?,
    private val onApplied: (Event) -> Unit,
    private val noting: (CommandResult<*>) -> Unit,
) {
    /**
     * Loads the history after [start] in as few requests as the bridge allows. Each answer is folded, cached in one
     * write, and passed to [commit] as one state, so nothing reaches the view before it is cached (ADR 0005) and
     * the phone never holds more than one state per answer. The socket's replay picks up from the last committed
     * state when this ends short of [Loaded.COMPLETE].
     *
     * With [confirm], the first request starts one event early, at `start.lastSeq`, and that event must match the
     * cached one ([continuesCache]). If it does not, your server's log for the session is not the one the cache
     * holds, as after its history was reset: the cache and fold of the session are dropped. With [reload] the
     * history then loads from the start; without it the load ends there, and the view loads it when you open it.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount") // One loop over pages, with one exit per way it can end.
    suspend fun load(
        start: SessionScreenState,
        confirm: Boolean,
        quiet: Boolean = false,
        reload: Boolean = true,
        commit: suspend (SessionScreenState) -> Unit,
    ): Loaded {
        val sessionId = start.sessionId
        var state = start
        var askAfter = if (confirm) (start.lastSeq - 1).coerceAtLeast(0) else start.lastSeq
        while (true) {
            val answer = api.backlog(sessionId, askAfter).also { if (!quiet) noting(it) }
            if (answer == CommandResult.NotFound) return Loaded.NOT_FOUND
            val page = (answer as? CommandResult.Ok)?.value ?: return Loaded.INCOMPLETE
            // Null when the page cannot tell: an empty page with more to come.
            val continues = if (askAfter < state.lastSeq) continuesCache(sessionId, askAfter, page) else true
            if (continues == null) return Loaded.INCOMPLETE
            if (!continues) {
                forgetSession(sessionId)
                if (!reload) return Loaded.INCOMPLETE
                state = SessionScreenState(sessionId)
                commit(state)
                askAfter = 0
                continue
            }
            val folded = foldAnswer(state, page.events)
            // Not atomic with the commit below: a cancel between them leaves the cache ahead of the fold. That is
            // safe because the store replaces a row with the same (session_id, seq), and every later load or socket
            // resumes from the fold's lastSeq, so those events are cached again and folded once.
            store.appendAll(folded.applied)
            folded.applied.forEach(onApplied)
            if (folded.applied.isNotEmpty()) commit(folded.state)
            state = folded.state
            when {
                folded.gap -> return Loaded.INCOMPLETE

                !page.more -> return Loaded.COMPLETE

                // An answer that moved nothing would ask the same question forever.
                folded.applied.isEmpty() -> return Loaded.INCOMPLETE
            }
            askAfter = state.lastSeq
        }
    }

    /**
     * A background load of [sessionId] after [afterSeq] (ADR 0022). A session with a kept fold there folds the answer
     * into it. Any other is only cached: its history is folded when you open it. A load that moved nothing, although
     * the list said there was more, counts as [Loaded.INCOMPLETE].
     */
    suspend fun loadQuietly(
        sessionId: String,
        afterSeq: Long,
    ): Loaded {
        val pairing = pairing()
        val kept = folds.peek(sessionId)?.takeIf { it.lastSeq == afterSeq } ?: return cacheBacklog(sessionId, afterSeq)
        val loaded = load(kept, confirm = true, quiet = true, reload = false) { folds.put(it, pairing) }
        val moved = (folds.peek(sessionId)?.lastSeq ?: afterSeq) > afterSeq
        return if (loaded == Loaded.COMPLETE && !moved) Loaded.INCOMPLETE else loaded
    }

    /**
     * Caches the history of [sessionId] after [afterSeq] without folding it, for [loadQuietly]. Like the view's load,
     * it asks from one event early and checks that event against the cache. On a mismatch it drops the session's
     * cache and leaves the history for the view to load when you open it.
     */
    @Suppress("ReturnCount") // One loop over pages, with one exit per way it can end.
    private suspend fun cacheBacklog(
        sessionId: String,
        afterSeq: Long,
    ): Loaded {
        var after = afterSeq
        var askAfter = (afterSeq - 1).coerceAtLeast(0)
        while (true) {
            val answer = api.backlog(sessionId, askAfter)
            if (answer == CommandResult.NotFound) return Loaded.NOT_FOUND
            val page = (answer as? CommandResult.Ok)?.value ?: return Loaded.INCOMPLETE
            val continues = askAfter == after || continuesCache(sessionId, askAfter, page) == true
            if (!continues) {
                // An empty page with more to come says nothing. Anything else means the log was reset.
                if (page.events.isNotEmpty() || !page.more) forgetSession(sessionId)
                return Loaded.INCOMPLETE
            }
            val fresh = page.events.filter { it.sessionId == sessionId && it.seq > after }
            if (fresh.isEmpty()) return Loaded.INCOMPLETE
            store.appendAll(fresh)
            fresh.forEach(onApplied)
            if (!page.more) return Loaded.COMPLETE
            after = fresh.last().seq
            askAfter = after
        }
    }

    /**
     * Whether [page], asked for the events after [askedAfter], one before the cache's last, continues the cached log
     * of [sessionId]: its first event must be the cached one. Null when the page cannot tell, being empty with more
     * to come. A complete empty page means your server has no such event, so the log is not the cached one.
     */
    private suspend fun continuesCache(
        sessionId: String,
        askedAfter: Long,
        page: SessionBacklog,
    ): Boolean? {
        val overlap = page.events.firstOrNull()
        return when {
            overlap == null && page.more -> null
            overlap == null -> false
            else -> overlap == store.eventsPage(sessionId, askedAfter, limit = 1).firstOrNull()
        }
    }

    /** Drops the cached history and fold of [sessionId], whose log on your server is not the one cached. */
    private suspend fun forgetSession(sessionId: String) {
        store.forgetSession(sessionId)
        folds.forget(sessionId)
    }
}
