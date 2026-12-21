package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The latest fold of each session used recently, with the `seq` it reached, so opening a session again does not
 * fold its whole cached history: only the events cached after that `seq` are folded on top (ADR 0022). Everything
 * that applies events for a session keeps its fold here with [put].
 *
 * The folds live as long as the process, so a change to [SessionReducer] in a new build always starts from a full
 * fold. They hold what the cache holds, so [clear] goes with every [EventStore.clear].
 *
 * @param capacity how many sessions keep their fold. The least recently used one is dropped first, and its next
 *   open folds from the cache again.
 */
internal class SessionFolds(
    private val store: EventStore,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    // Guards folds and loaders. Held only for a map lookup or update, never across a suspension.
    private val guard = Any()
    private val folds = LinkedHashMap<String, SessionScreenState>(capacity, LOAD_FACTOR, true)
    private val loaders = mutableMapOf<String, Mutex>()

    /**
     * The fold of everything cached for [sessionId]: the kept fold with the cached events after it applied, or a
     * full fold of the cache when none is kept. Stops at the first gap, as [SessionReducer.fold] does.
     */
    suspend fun current(sessionId: String): SessionScreenState {
        val kept = peek(sessionId)
        val state =
            if (kept == null) {
                SessionReducer.fold(sessionId, store.events(sessionId))
            } else {
                store.eventsAfter(sessionId, kept.lastSeq).fold(kept) { state, event ->
                    SessionReducer.reduce(state, event).state
                }
            }
        put(state)
        return state
    }

    /** The kept fold of [sessionId], without reading the cache, or null when none is kept. */
    fun peek(sessionId: String): SessionScreenState? = synchronized(guard) { folds[sessionId] }

    /** Keeps [state] as its session's fold, unless a fold that reached further is kept already. */
    fun put(state: SessionScreenState) {
        synchronized(guard) {
            val kept = folds[state.sessionId]
            if (kept != null && kept.lastSeq > state.lastSeq) return
            folds[state.sessionId] = state
            if (folds.size > capacity) folds.remove(folds.keys.first())
        }
    }

    /**
     * Runs [block] while no other loader of [sessionId] runs, so a quiet background load and the session's own
     * view never ask the bridge for the same history twice. The view waits for a background load already on its
     * way, and then starts from what it brought.
     */
    suspend fun <T> loading(
        sessionId: String,
        block: suspend () -> T,
    ): T {
        val lock = synchronized(guard) { loaders.getOrPut(sessionId) { Mutex() } }
        return lock.withLock { block() }
    }

    /** Forgets every fold, as the cache is cleared or the app pairs with another server. */
    fun clear() {
        synchronized(guard) { folds.clear() }
    }

    private companion object {
        // The five sessions loaded in the background, the one on screen, and a little slack.
        const val DEFAULT_CAPACITY = 8
        const val LOAD_FACTOR = 0.75f
    }
}
