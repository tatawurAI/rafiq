package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ContentBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * The latest fold of each session used recently, with the `seq` it reached, so opening a session again does not
 * fold its whole cached history: only the events cached after that `seq` are folded on top (ADR 0022). Everything
 * that applies events for a session keeps its fold here with [put], when a load ends and when it stops streaming.
 *
 * The folds live as long as the process. With [snapshots], each kept fold is also written to the cache, and the first
 * open after the process ended starts from it. A snapshot from another build is not used, so a change to
 * [SessionReducer] in a new build still starts from a full fold. Each fold belongs to the server it came from:
 * [pairWith] forgets every fold when the app pairs with another server or unpairs, and a [put] stamped with any other
 * server is dropped, so a load that finishes after the change cannot bring an old server's chat back.
 *
 * @param pairing the `baseUrl` of the server paired when the folds start, or null for none.
 * @param capacity how many sessions keep their fold.
 * @param budgetBytes about how much memory the kept folds may hold together, by [estimatedBytes]. The least recently
 *   used fold is dropped first, and its next open folds from the cache again.
 * @param snapshots where kept folds are also written, so they outlive the process, or null to keep them in memory only.
 */
internal class SessionFolds(
    private val store: EventStore,
    pairing: String?,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val budgetBytes: Long = DEFAULT_BUDGET_BYTES,
    private val snapshots: FoldSnapshots? = null,
) {
    // Guards everything below. Held only for a map lookup or update, never across a suspension.
    private val guard = Any()
    private var pairing: String? = pairing
    private val folds = LinkedHashMap<String, Kept>(capacity, LOAD_FACTOR, true)
    private var totalBytes = 0L
    private val loaders = mutableMapOf<String, Loader>()
    private val walks = AtomicInteger()

    /**
     * How many times [put] has walked a whole fold to estimate its size. A walk costs as much as the chat is long,
     * so it belongs at the end of a load, not on every event.
     */
    val sizeWalks: Int get() = walks.get()

    /**
     * The fold of everything cached for [sessionId]: the kept fold with the cached events after it applied, else the
     * session's snapshot in the cache with them ([FoldSnapshots.restore]), or a full fold of the cache when there is
     * neither or the cache no longer reaches them. Either way the cache is read a page at a time ([foldCached]). Stops
     * at the first gap, as [SessionReducer.fold] does. [pairedWith] is the server the cache belongs to.
     */
    suspend fun current(
        sessionId: String,
        pairedWith: String?,
    ): SessionScreenState {
        val cachedTo = store.lastSeq(sessionId)
        // A cache that lost rows the fold has, as when it was cleared, no longer backs the fold.
        val base =
            peek(sessionId)?.takeIf { it.lastSeq <= cachedTo }
                ?: snapshots?.restore(sessionId, cachedTo)
                ?: SessionScreenState(sessionId)
        val state = store.foldCached(base)
        put(state, pairedWith)
        return state
    }

    /** The kept fold of [sessionId], without reading the cache, or null when none is kept. */
    fun peek(sessionId: String): SessionScreenState? = synchronized(guard) { folds[sessionId]?.state }

    /**
     * Keeps [state] as its session's fold, unless a fold that reached further is kept already, or [pairedWith] is not
     * the server the folds belong to now. A fold bigger than the whole budget is not kept at all, and an older fold of
     * its session goes too: keeping it would hold more than the budget allows, and its next open folds the cache again.
     * A fold that is kept is also written to the cache a little later ([FoldSnapshots.save]). One too big to keep is
     * not: restoring it would hold as much and take about as long as folding the cache.
     */
    fun put(
        state: SessionScreenState,
        pairedWith: String?,
    ) {
        walks.incrementAndGet()
        val bytes = state.estimatedBytes()
        synchronized(guard) {
            val further = folds[state.sessionId]?.let { it.state.lastSeq > state.lastSeq } == true
            if (pairedWith != pairing || further) return
            folds.remove(state.sessionId)?.let { totalBytes -= it.bytes }
            if (bytes <= budgetBytes) {
                folds[state.sessionId] = Kept(state, bytes)
                totalBytes += bytes
            }
            while (folds.size > capacity || totalBytes > budgetBytes) {
                val oldest = folds.keys.first()
                folds.remove(oldest)?.let { totalBytes -= it.bytes }
            }
        }
        if (bytes <= budgetBytes) snapshots?.save(state)
    }

    /** Forgets the fold of [sessionId], and any write of its snapshot on its way, as when its cache is thrown away. */
    fun forget(sessionId: String) {
        synchronized(guard) { folds.remove(sessionId)?.let { totalBytes -= it.bytes } }
        snapshots?.forget(sessionId)
    }

    /** The folds now belong to [baseUrl]. A different server, or none, forgets every fold first. */
    fun pairWith(baseUrl: String?) {
        synchronized(guard) {
            if (baseUrl == pairing) return
            pairing = baseUrl
            folds.clear()
            totalBytes = 0
        }
        snapshots?.forgetAll()
    }

    /**
     * Runs a quiet background load of [sessionId], waiting for any other load of it to finish. Returns null when the
     * session's view took over and cancelled it. [block] should check, first thing, that no view of the session is
     * open: a view that opened just before [block] was registered could not cancel it.
     */
    suspend fun <T> inBackground(
        sessionId: String,
        block: suspend () -> T,
    ): T? =
        withLoader(sessionId) { loader ->
            loader.lock.withLock {
                coroutineScope {
                    val work = async { block() }
                    synchronized(guard) { loader.background = work }
                    try {
                        work.await()
                    } catch (cancelled: CancellationException) {
                        // Only the view cancels the work alone. Anything else cancelled this caller as well.
                        if (currentCoroutineContext().isActive) null else throw cancelled
                    } finally {
                        synchronized(guard) { loader.background = null }
                    }
                }
            }
        }

    /**
     * Runs the view's own load of [sessionId]. A background load of it is cancelled first, so the view never waits
     * for a slow or stuck request it did not make. What that load had cached by then stays cached.
     */
    suspend fun <T> inView(
        sessionId: String,
        block: suspend () -> T,
    ): T =
        withLoader(sessionId) { loader ->
            synchronized(guard) { loader.background }?.cancel()
            loader.lock.withLock { block() }
        }

    /** How many sessions have a load running or waiting. */
    fun loadsInUse(): Int = synchronized(guard) { loaders.size }

    private suspend fun <T> withLoader(
        sessionId: String,
        block: suspend (Loader) -> T,
    ): T {
        val loader = synchronized(guard) { loaders.getOrPut(sessionId) { Loader() }.also { it.users++ } }
        try {
            return block(loader)
        } finally {
            synchronized(guard) {
                loader.users--
                if (loader.users == 0) loaders.remove(sessionId)
            }
        }
    }

    private class Kept(
        val state: SessionScreenState,
        val bytes: Long,
    )

    /** One session's loads. [users] counts the loads holding or waiting for [lock], so an idle one can go. */
    private class Loader {
        val lock = Mutex()
        var users = 0
        var background: Deferred<*>? = null
    }

    private companion object {
        // The five sessions loaded in the background, the one on screen, and a little slack.
        const val DEFAULT_CAPACITY = 8

        // About four folds of the 6,402-event session measured in ADR 0022 (6.6 MiB each), well inside the heap
        // Android gives the app. A fold holds only its current conversation (ADR 0023), so a long session fits too.
        const val DEFAULT_BUDGET_BYTES = 32L * 1024 * 1024
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * About how many bytes of heap [this] holds: the text in its timelines, two bytes a character, plus a fixed cost per
 * item for the objects around it. On the emulator a fold of 2,000 items and 2.4 million characters held 6.6 MiB,
 * and this estimates 6.6 MiB for it (ADR 0022).
 */
internal fun SessionScreenState.estimatedBytes(): Long = timelines.values.sumOf { it.estimatedBytes() }

/** About how many bytes of heap [this] holds, as [SessionScreenState.estimatedBytes] counts them. */
internal fun List<TimelineItem>.estimatedBytes(): Long = sumOf { it.estimatedBytes() }

internal fun TimelineItem.estimatedBytes(): Long {
    // Not an exhaustive when: an item kind added later is small, and should not need a change here.
    val chars =
        if (this is TimelineItem.Message) {
            blocks.sumOf { it.textLength() }
        } else if (this is TimelineItem.Tool) {
            inputSummary.length.toLong() + (output?.length ?: 0)
        } else if (this is TimelineItem.Notice) {
            text.length.toLong()
        } else {
            0L
        }
    return ITEM_BYTES + CHAR_BYTES * chars
}

private fun ContentBlock.textLength(): Long =
    when (this) {
        is ContentBlock.Text -> text.length.toLong()
        is ContentBlock.Markdown -> markdown.length.toLong()
        else -> 0L
    }

// Measured: what the fold held beyond its text, per item (ADR 0022).
private const val ITEM_BYTES = 1_000L
private const val CHAR_BYTES = 2L
