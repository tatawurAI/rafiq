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
 */
internal suspend fun EventStore.foldCached(
    state: SessionScreenState,
    untilSeq: Long = Long.MAX_VALUE,
    pageSize: Int = CACHE_PAGE,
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
    }
    return folded
}

/**
 * The earlier conversations of [threadId] in [state], read back from the cache for its open "Earlier conversation"
 * row (ADR 0023). Each conversation is folded on its own, newest first, from the threads [state] knows, and kept while
 * all of them together stay within [budgetBytes] by [estimatedBytes]. The newest one is always kept. What did not fit
 * is counted in [EarlierHistory.notShown].
 *
 * The items are as they were when their conversation ended. A card that was still live then stayed in [state], and
 * [ai.tatawur.rafiq.client.chatTimeline] shows that one instead. A sign-in that has ended since is left out, since
 * its card would offer what is over.
 */
internal suspend fun EventStore.earlierHistory(
    state: SessionScreenState,
    threadId: String,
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
    var bytes = 0L
    var shown = 0
    for (k in record.starts.indices.reversed()) {
        val folded = foldCached(seed.copy(lastSeq = bounds[k] - 1), untilSeq = bounds[k + 1], pageSize = pageSize)
        val part =
            family
                .associateWith { id -> folded.timelines[id].orEmpty().filterNot { it.isEndedSignIn(state) } }
                .filterValues { it.isNotEmpty() }
        val partBytes = part.values.sumOf { it.estimatedBytes() }
        if (parts.isNotEmpty() && bytes + partBytes > budgetBytes) break
        parts.addFirst(part)
        bytes += partBytes
        shown += part[threadId].orEmpty().count { it is TimelineItem.Message }
    }
    val timelines =
        family
            .associateWith { id -> parts.flatMap { it[id].orEmpty() } }
            .filterValues { it.isNotEmpty() }
    return EarlierHistory(threadId, start, timelines, notShown = (record.messages - shown).coerceAtLeast(0))
}

private fun TimelineItem.isEndedSignIn(state: SessionScreenState): Boolean {
    val signIn = (this as? TimelineItem.Notice)?.detail as? NoticeDetail.SignIn ?: return false
    return signIn.authId in state.authOutcomes
}

// About 4 MB of event JSON at the 4,000-character tool output the tmux reader sends at most, as one read.
internal const val CACHE_PAGE = 1_000

// Half the kept folds' budget (ADR 0022): what an open earlier conversation may hold beside the current one.
internal const val EARLIER_BUDGET_BYTES = 16L * 1024 * 1024
