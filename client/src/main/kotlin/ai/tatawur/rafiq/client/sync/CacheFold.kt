package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.EARLIER_PAGE_BYTES
import ai.tatawur.rafiq.client.EARLIER_WINDOW_BYTES
import ai.tatawur.rafiq.client.EarlierFold
import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.Reduction
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.heldBytes
import ai.tatawur.rafiq.client.roomFor
import ai.tatawur.rafiq.client.subagentsOf

/**
 * [state] with the cached events after it applied, read [pageSize] at a time, so only one page of the history is in
 * memory beside the fold (ADR 0023). Stops before [untilSeq], and at the first gap, as [SessionReducer.fold] does.
 * [afterPage] may change the fold after each page, such as to let go of what it does not need.
 */
internal suspend fun EventStore.foldCached(
    state: SessionScreenState,
    untilSeq: Long = Long.MAX_VALUE,
    pageSize: Int = CACHE_PAGE,
    afterPage: (SessionScreenState) -> SessionScreenState = { it },
): SessionScreenState {
    var folded = state
    var more = true
    while (more) {
        val page = eventsPage(folded.sessionId, folded.lastSeq, pageSize)
        more = page.isNotEmpty()
        for (event in page) {
            val reduction = if (event.seq < untilSeq) SessionReducer.reduce(folded, event) else null
            if (reduction !is Reduction.Applied) {
                more = false
                break
            }
            folded = reduction.state
        }
        folded = afterPage(folded)
    }
    return folded
}

/**
 * The earlier conversations of [threadId] in [state], read back from the cache for its open "Earlier conversation"
 * row (ADR 0023): the first page of its window, the newest items before the current conversation. See [readOlder].
 */
internal suspend fun EventStore.earlierHistory(
    state: SessionScreenState,
    threadId: String,
    pageBytes: Long = EARLIER_PAGE_BYTES,
    pageSize: Int = CACHE_PAGE,
): EarlierHistory {
    val start = state.conversationStarts[threadId] ?: 0
    val reader =
        EarlierReader.of(state, threadId, pageSize)
            ?: return EarlierHistory(threadId, start, emptyMap(), notShown = 0)
    val page = reader.readOlder(this, beforeSeq = start, pageBytes)
    return reader.window(page.items, page.fromSeq, start, newerHidden = 0)
}

/**
 * [window] with the page of items before it read and put at its top, for "Load older". The window makes room for the
 * page first, as [roomFor] says, unless the caller already did. The same window when nothing older is left.
 */
internal suspend fun EventStore.earlierOlder(
    state: SessionScreenState,
    window: EarlierHistory,
    pageBytes: Long = EARLIER_PAGE_BYTES,
    windowBytes: Long = EARLIER_WINDOW_BYTES,
    pageSize: Int = CACHE_PAGE,
): EarlierHistory {
    val reader = EarlierReader.of(state, window.threadId, pageSize)
    if (reader == null || !window.hasOlder) return window
    val kept = window.roomFor(EarlierPage.OLDER, windowBytes, pageBytes)
    // The page may fill what the window left: the two never hold more than the window's budget.
    val page = reader.readOlder(this, beforeSeq = kept.fromSeq, windowBytes - kept.heldBytes())
    return reader.window(
        joined(page.items, kept.timelines),
        page.fromSeq,
        kept.untilSeq,
        kept.newerHidden,
    )
}

/**
 * [window] with the page of items after it read and put at its end, for "Load newer": the items an earlier "Load
 * older" let go of. The window makes room for the page first, as [roomFor] says, unless the caller already did. The
 * same window when nothing newer is left out.
 */
internal suspend fun EventStore.earlierNewer(
    state: SessionScreenState,
    window: EarlierHistory,
    pageBytes: Long = EARLIER_PAGE_BYTES,
    windowBytes: Long = EARLIER_WINDOW_BYTES,
    pageSize: Int = CACHE_PAGE,
): EarlierHistory {
    val reader = EarlierReader.of(state, window.threadId, pageSize)
    if (reader == null || !window.hasNewer) return window
    val kept = window.roomFor(EarlierPage.NEWER, windowBytes, pageBytes)
    val page = reader.readNewer(this, fromSeq = kept.untilSeq, windowBytes - kept.heldBytes())
    val read = page.items[window.threadId].orEmpty().count { it is TimelineItem.Message }
    val hidden = if (page.untilSeq >= reader.start) 0 else (kept.newerHidden - read).coerceAtLeast(0)
    return reader.window(joined(kept.timelines, page.items), kept.fromSeq, page.untilSeq, hidden)
}

/** Two sets of timelines, [older] first, with an item both hold kept once, as [newer] has it. */
private fun joined(
    older: Map<String, List<TimelineItem>>,
    newer: Map<String, List<TimelineItem>>,
): Map<String, List<TimelineItem>> =
    (older.keys + newer.keys).associateWith { id ->
        (older[id].orEmpty() + newer[id].orEmpty())
            .asReversed()
            .distinctBy { it.javaClass to it.key }
            .sortedBy { it.seq }
    }

/**
 * Reads the earlier conversations of [threadId] from the cache, a window of `seq` at a time (ADR 0023). Each
 * conversation is folded on its own from its start, from the threads the session knows, so a card in the window shows
 * its state at the end of its conversation, also when it started before the window or changed after it. Only the
 * window's items are kept while the fold runs, and those past the budget go as soon as they pass it, so the read holds
 * about one page beside the fold, however long the conversation. Time grows with the conversation, memory does not.
 *
 * The estimate counts text and a measured cost per item, not the lists that hold the items, so a budget is a little
 * under what the read holds.
 *
 * A sign-in that has ended since is left out, since its card would offer what is over.
 */
private class EarlierReader(
    private val state: SessionScreenState,
    private val threadId: String,
    private val record: EarlierFold,
    private val pageSize: Int,
) {
    val start = state.conversationStarts[threadId] ?: 0
    private val family = state.subagentsOf(threadId) + threadId
    private val seed = SessionScreenState(state.sessionId, session = state.session, threads = state.threads)

    // Conversation k runs from bounds[k] up to bounds[k + 1]. The last bound is the current conversation's start.
    private val bounds = listOf(1L) + record.starts

    /** The newest items before [beforeSeq] within [budgetBytes], and the `seq` the page starts at, or 0 for none. */
    suspend fun readOlder(
        store: EventStore,
        beforeSeq: Long,
        budgetBytes: Long,
    ): Page {
        val parts = ArrayDeque<Map<String, List<TimelineItem>>>()
        var room = budgetBytes
        var fromSeq = 0L
        for (k in (record.starts.lastIndex downTo 0).filter { bounds[it] < beforeSeq }) {
            val read = store.readConversation(k, Window(Long.MIN_VALUE, beforeSeq), keepNewest = true, room)
            parts.addFirst(read.items)
            room -= read.bytes
            if (read.cut || room <= 0) {
                fromSeq = if (read.cut) read.window.fromSeq else bounds[k]
                break
            }
        }
        return Page(parts.fold(emptyMap()) { older, part -> joined(older, part) }, fromSeq, beforeSeq)
    }

    /** The oldest items from [fromSeq] on, within [budgetBytes], and the `seq` the page ends before. */
    suspend fun readNewer(
        store: EventStore,
        fromSeq: Long,
        budgetBytes: Long,
    ): Page {
        var items = emptyMap<String, List<TimelineItem>>()
        var room = budgetBytes
        var untilSeq = start
        for (k in record.starts.indices.filter { bounds[it + 1] > fromSeq }) {
            val read = store.readConversation(k, Window(fromSeq, Long.MAX_VALUE), keepNewest = false, room)
            items = joined(items, read.items)
            room -= read.bytes
            if (read.cut || room <= 0) {
                untilSeq = if (read.cut) read.window.untilSeq else bounds[k + 1]
                break
            }
        }
        return Page(items, fromSeq, untilSeq)
    }

    /** The row's window: [timelines] of the items from [fromSeq] up to [untilSeq], with its counts. */
    fun window(
        timelines: Map<String, List<TimelineItem>>,
        fromSeq: Long,
        untilSeq: Long,
        newerHidden: Int,
    ): EarlierHistory {
        val shownTimelines =
            timelines
                .mapValues { (_, list) -> list.filterNot { it.isEndedSignIn(state) } }
                .filterValues { it.isNotEmpty() }
        val shown = shownTimelines[threadId].orEmpty().count { it is TimelineItem.Message }
        return EarlierHistory(
            threadId = threadId,
            start = start,
            timelines = shownTimelines,
            notShown = (record.messages - shown).coerceAtLeast(0),
            fromSeq = fromSeq,
            untilSeq = untilSeq,
            newerHidden = newerHidden,
            // The record's first seq is the oldest of the thread's and its subagents' items that went.
            hasOlder = fromSeq > 0 && fromSeq > record.firstSeq,
        )
    }

    /**
     * The items of conversation [k] in [window] that fit in [budgetBytes]: its newest with [keepNewest], else its
     * oldest. The window narrows as items go, and an item that went never comes back, even when a later event
     * updates it, so the read stays within the budget.
     */
    private suspend fun EventStore.readConversation(
        k: Int,
        window: Window,
        keepNewest: Boolean,
        budgetBytes: Long,
    ): ConversationRead {
        var shown = window
        var cut = false
        val gone = mutableSetOf<Pair<Class<out TimelineItem>, String>>()
        val folded =
            foldCached(seed.copy(lastSeq = bounds[k] - 1), bounds[k + 1], pageSize) { folding ->
                val items = family.flatMap { folding.timelines[it].orEmpty() }
                val inside = items.filter { it.seq in shown && (it.javaClass to it.key) !in gone }
                var bytes = inside.sumOf { it.estimatedBytes() }
                if (bytes > budgetBytes) {
                    cut = true
                    val order = if (keepNewest) inside.sortedBy { it.seq } else inside.sortedByDescending { it.seq }
                    for (item in order) {
                        if (bytes <= budgetBytes) break
                        bytes -= item.estimatedBytes()
                        shown = if (keepNewest) shown.copy(fromSeq = item.seq + 1) else shown.copy(untilSeq = item.seq)
                    }
                }
                items.filterNot { it.seq in shown }.forEach { gone += it.javaClass to it.key }
                folding.copy(
                    timelines =
                        family
                            .mapNotNull { id ->
                                folding.timelines[id]?.let { list ->
                                    id to list.filter { it.seq in shown && (it.javaClass to it.key) !in gone }
                                }
                            }.toMap(),
                )
            }
        val items = family.associateWith { folded.timelines[it].orEmpty() }.filterValues { it.isNotEmpty() }
        return ConversationRead(items, items.values.sumOf { it.estimatedBytes() }, cut, shown)
    }

    companion object {
        fun of(
            state: SessionScreenState,
            threadId: String,
            pageSize: Int,
        ): EarlierReader? = state.earlier[threadId]?.let { EarlierReader(state, threadId, it, pageSize) }
    }
}

/** The `seq` an item was created at that a read keeps: from [fromSeq] up to, not including, [untilSeq]. */
private data class Window(
    val fromSeq: Long,
    val untilSeq: Long,
) {
    operator fun contains(seq: Long) = seq >= fromSeq && seq < untilSeq
}

/** One read's [items] by thread, from [fromSeq] up to [untilSeq]. */
private class Page(
    val items: Map<String, List<TimelineItem>>,
    val fromSeq: Long,
    val untilSeq: Long,
)

/** What one earlier conversation left: its [items], their [bytes] by the estimate, whether it was [cut], and where. */
private class ConversationRead(
    val items: Map<String, List<TimelineItem>>,
    val bytes: Long,
    val cut: Boolean,
    val window: Window,
)

private fun TimelineItem.isEndedSignIn(state: SessionScreenState): Boolean {
    val signIn = (this as? TimelineItem.Notice)?.detail as? NoticeDetail.SignIn ?: return false
    return signIn.authId in state.authOutcomes
}

// About 4 MB of event JSON at the 4,000-character tool output the tmux reader sends at most, as one read.
internal const val CACHE_PAGE = 1_000
