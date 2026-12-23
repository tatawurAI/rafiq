package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.Reduction
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.TimelineItem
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
 * row (ADR 0023): its items and its subagents' from before [beforeSeq], newest first, until they hold [budgetBytes] by
 * [estimatedBytes]. Each conversation is folded on its own, from the threads [state] knows, a page at a time, and the
 * oldest items are let go of as soon as they pass the budget, so even one conversation that ran for days is read
 * within it. What is left out is counted in [EarlierHistory.notShown]. A later page of older items can start where
 * this one stops.
 *
 * The estimate counts text and a measured cost per item, not the lists that hold the items, so the budget is a little
 * under what the read holds.
 *
 * The items are as they were when their conversation ended. A card that was still live then stayed in [state], and
 * [ai.tatawur.rafiq.client.chatTimeline] shows that one instead. A sign-in that has ended since is left out, since
 * its card would offer what is over. An item that two conversations both hold, as when an old step was updated after
 * its conversation ended, is kept once, as the later conversation has it.
 */
internal suspend fun EventStore.earlierHistory(
    state: SessionScreenState,
    threadId: String,
    beforeSeq: Long = state.conversationStarts[threadId] ?: 0,
    budgetBytes: Long = EARLIER_BUDGET_BYTES,
    pageSize: Int = CACHE_PAGE,
): EarlierHistory {
    val start = state.conversationStarts[threadId] ?: 0
    val record = state.earlier[threadId] ?: return EarlierHistory(threadId, start, emptyMap(), notShown = 0)
    val family = state.subagentsOf(threadId) + threadId
    val seed = SessionScreenState(state.sessionId, session = state.session, threads = state.threads)
    // Conversation k runs from bounds[k] up to bounds[k + 1].
    val bounds = listOf(1L) + record.starts
    val parts = ArrayDeque<Map<String, List<TimelineItem>>>()
    var room = budgetBytes
    var k = record.starts.lastIndex
    var full = false
    while (k >= 0 && !full) {
        val until = minOf(bounds[k + 1], beforeSeq)
        if (bounds[k] < until) {
            val read = readConversation(seed.copy(lastSeq = bounds[k] - 1), until, family, room, pageSize)
            parts.addFirst(read.items)
            room -= read.bytes
            full = read.cut || room <= 0
        }
        k--
    }
    val timelines =
        family
            .associateWith { id ->
                parts
                    .flatMap { it[id].orEmpty() }
                    .filterNot { it.isEndedSignIn(state) }
                    .asReversed()
                    .distinctBy { it.javaClass to it.key }
                    .sortedBy { it.seq }
            }.filterValues { it.isNotEmpty() }
    val shown = timelines[threadId].orEmpty().count { it is TimelineItem.Message }
    return EarlierHistory(threadId, start, timelines, notShown = (record.messages - shown).coerceAtLeast(0))
}

/** The items of [family] that one conversation's events, from [seed] up to [untilSeq], leave within [budgetBytes]. */
private suspend fun EventStore.readConversation(
    seed: SessionScreenState,
    untilSeq: Long,
    family: Set<String>,
    budgetBytes: Long,
    pageSize: Int,
): ConversationRead {
    var cut = false
    val folded =
        foldCached(seed, untilSeq, pageSize) { state ->
            val (kept, trimmed) = state.keptWithin(family, budgetBytes)
            if (trimmed) cut = true
            kept
        }
    val items = family.associateWith { folded.timelines[it].orEmpty() }.filterValues { it.isNotEmpty() }
    return ConversationRead(items, items.values.sumOf { it.estimatedBytes() }, cut)
}

/**
 * [this] with only the timelines of [family], and of those only the newest items that fit in [budgetBytes], and
 * whether older items had to go. The same state when it holds nothing more.
 */
private fun SessionScreenState.keptWithin(
    family: Set<String>,
    budgetBytes: Long,
): Pair<SessionScreenState, Boolean> {
    val items = family.flatMap { timelines[it].orEmpty() }
    var bytes = items.sumOf { it.estimatedBytes() }
    val over = bytes > budgetBytes
    if (!over && timelines.keys.all { it in family }) return this to false
    var cutSeq = Long.MIN_VALUE
    if (over) {
        for (item in items.sortedBy { it.seq }) {
            if (bytes <= budgetBytes) break
            bytes -= item.estimatedBytes()
            cutSeq = item.seq + 1
        }
    }
    return copy(
        timelines =
            family
                .mapNotNull { id -> timelines[id]?.let { list -> id to list.filter { it.seq >= cutSeq } } }
                .toMap(),
    ) to over
}

/** What one earlier conversation left: its [items] by thread, their [bytes] by the estimate, and whether it was [cut]. */
private class ConversationRead(
    val items: Map<String, List<TimelineItem>>,
    val bytes: Long,
    val cut: Boolean,
)

private fun TimelineItem.isEndedSignIn(state: SessionScreenState): Boolean {
    val signIn = (this as? TimelineItem.Notice)?.detail as? NoticeDetail.SignIn ?: return false
    return signIn.authId in state.authOutcomes
}

// About 4 MB of event JSON at the 4,000-character tool output the tmux reader sends at most, as one read.
internal const val CACHE_PAGE = 1_000

// Half the kept folds' budget (ADR 0022): what an open earlier conversation may hold beside the current one.
internal const val EARLIER_BUDGET_BYTES = 16L * 1024 * 1024
