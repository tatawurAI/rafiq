package ai.tatawur.rafiq.client

/**
 * A thread's timeline as the chat shows it. Everything from before the thread's latest `conversation_started` folds
 * into one [TimelineItem.EarlierConversation] row at the top, so a new conversation starts on a clear screen and
 * nothing of the old one is lost. With [expanded] the earlier items follow that row, in their order.
 *
 * A card you can still act on stays out of the fold, because it is about the session, not the conversation: a
 * port that still listens, a preview still open, a sign-in still waiting, and a step whose approval still waits.
 *
 * The state keeps only the current conversation (ADR 0023), so the earlier items come from [history], read from the
 * cache when you opened the row. Until it is there the open row shows it is loading. A subagent thread of an earlier
 * conversation takes its earlier items from its owner's [history] in the same way.
 *
 * The read is a window of the earlier conversations (ADR 0023). The row offers "Load older" when there are older
 * items than the window holds, and a [TimelineItem.EarlierNewer] after the window offers "Load newer" when it let
 * newer ones go.
 *
 * @param expanded true while you have the thread's earlier conversation open. View state only.
 * @param history the earlier conversations read back for [threadId] or for the thread that owns it, or null.
 * @param paging the page being read for the open row, if one is. View state only.
 */
fun SessionScreenState.chatTimeline(
    threadId: String,
    expanded: Boolean,
    history: EarlierHistory? = null,
    paging: EarlierPage? = null,
): List<TimelineItem> {
    // Keys are only unique within one item type, and the chat keys its rows by type and key: two rows with the same
    // ones would crash it. The reducer and the read never give two, so this guards against a log that does something
    // unforeseen, and keeps a message and a step that share an id. The read is deduplicated once, in [view], and
    // against these items.
    // The reducer's timeline knows when no two of its items share a type and key, so the usual chat is not walked.
    val all = timelines[threadId].orEmpty()
    val items = if (all is Timeline && all.distinctSlots) all else all.distinctBy { it.javaClass to it.key }
    val loaded = history?.takeIf { conversationStarts[it.threadId] == it.start }
    return if (loaded != null && loaded.threadId != threadId) {
        val view = loaded.view(threadId, items, items)
        Joined(listOf(view.inside, view.after))
    } else {
        foldedTimeline(threadId, items, expanded, loaded, paging)
    }
}

/** [items], the timeline of [threadId], with its earlier conversations folded into one row. See [chatTimeline]. */
private fun SessionScreenState.foldedTimeline(
    threadId: String,
    items: List<TimelineItem>,
    expanded: Boolean,
    loaded: EarlierHistory?,
    paging: EarlierPage?,
): List<TimelineItem> {
    val start = conversationStarts[threadId] ?: Long.MIN_VALUE
    // A timeline is in seq order, so the items from before the start are a prefix, found without a walk. The
    // current conversation after it is taken as a view, not copied, so a streamed event does not copy the chat.
    val cut = items.countBefore(start)
    val before = items.subList(0, cut)
    val after = items.subList(cut, items.size)
    val live = if (before.isEmpty()) emptySet() else liveKeys(items)
    // Cards that were live when their conversation ended stay in the timeline, and fold once they are not.
    val (kept, stayed) = before.partition { it.key in live }
    val current = if (kept.isEmpty()) after else Joined(listOf(kept, after))
    val record = earlier[threadId] ?: EarlierFold()
    if (record.items == 0 && stayed.isEmpty()) return items
    val window = loaded.takeIf { expanded }
    val row =
        TimelineItem.EarlierConversation(
            key = EARLIER_KEY + threadId,
            seq = minOf(record.firstSeq, stayed.firstOrNull()?.seq ?: Long.MAX_VALUE),
            threadId = threadId,
            messages = record.messages + stayed.count { it is TimelineItem.Message },
            expanded = expanded,
            loading = expanded && (loaded == null || paging == EarlierPage.OLDER),
            notShown = window?.olderHidden ?: 0,
            hasOlder = window?.hasOlder == true,
            failed = window?.failed == EarlierPage.OLDER,
        )
    val parts =
        when {
            !expanded -> {
                listOf(current)
            }

            window == null -> {
                listOf(stayed, current)
            }

            else -> {
                val view = window.view(threadId, stayed, items)
                listOf(view.inside, newerEnd(window, paging), view.after, current)
            }
        }
    return Joined(listOf(listOf(row)) + parts)
}

/** "Load newer" after the open [window], when it let newer items go, or nothing. */
private fun newerEnd(
    window: EarlierHistory,
    paging: EarlierPage?,
): List<TimelineItem> =
    if (!window.hasNewer) {
        emptyList()
    } else {
        listOf(
            TimelineItem.EarlierNewer(
                key = EARLIER_KEY + window.threadId,
                seq = window.untilSeq,
                threadId = window.threadId,
                notShown = window.newerHidden,
                loading = paging == EarlierPage.NEWER,
                failed = window.failed == EarlierPage.NEWER,
            ),
        )
    }

/**
 * The read items of [threadId] in this window, with [stayed], the state's cards from before the current conversation,
 * in `seq` order: [EarlierView.Merged.inside] the window and [EarlierView.Merged.after] it, as a card that stayed live
 * can be newer than the window. A read item that the thread's [timeline] holds, by type and key, is left out: the
 * state's copy is the newer one, such as a step updated after its conversation ended.
 *
 * Built once for each window and the same cards, so a streamed event in the current conversation costs what that
 * conversation holds, not what the window holds.
 */
private fun EarlierHistory.view(
    threadId: String,
    stayed: List<TimelineItem>,
    timeline: List<TimelineItem>,
): EarlierView.Merged {
    val read = timelines[threadId].orEmpty()
    val memo = views.getOrPut(threadId) { EarlierView(read.mapTo(HashSet()) { it.javaClass to it.key }) }
    val conflicts = timeline.mapNotNullTo(HashSet()) { item -> (item.javaClass to item.key).takeIf { it in memo.read } }
    memo.last?.takeIf { it.stayed == stayed && it.conflicts == conflicts }?.let { return it }
    val merged =
        (read.filter { (it.javaClass to it.key) !in conflicts }.distinctBy { it.javaClass to it.key } + stayed)
            .sortedBy { it.seq }
    val (inside, after) = merged.partition { it.seq < untilSeq }
    return EarlierView.Merged(stayed, conflicts, inside, after).also { memo.last = it }
}

/** The chat's view of one thread in an [EarlierHistory]: the keys it read, and the last merge with the state. */
internal class EarlierView(
    val read: Set<Pair<Class<out TimelineItem>, String>>,
) {
    @Volatile var last: Merged? = null

    class Merged(
        val stayed: List<TimelineItem>,
        val conflicts: Set<Pair<Class<out TimelineItem>, String>>,
        val inside: List<TimelineItem>,
        val after: List<TimelineItem>,
    )
}

/** [parts] read as one list, without copying them. */
private class Joined(
    private val parts: List<List<TimelineItem>>,
) : AbstractList<TimelineItem>() {
    override val size: Int = parts.sumOf { it.size }

    override fun get(index: Int): TimelineItem {
        var at = index
        for (part in parts) {
            if (at < part.size) return part[at]
            at -= part.size
        }
        throw IndexOutOfBoundsException("$index of $size")
    }
}

/** True when you opened [threadId]'s earlier conversation at its current start. */
fun SessionScreenState.earlierExpanded(
    threadId: String,
    expandedAt: Map<String, Long>,
): Boolean {
    val start = conversationStarts[threadId] ?: return false
    return expandedAt[threadId] == start
}

/**
 * [expandedAt] after you tapped [threadId]'s earlier conversation row: it opens at the thread's current start, or
 * folds again. A thread with no conversation start has no row, and nothing changes.
 */
fun SessionScreenState.toggleEarlier(
    threadId: String,
    expandedAt: Map<String, Long>,
): Map<String, Long> {
    val start = conversationStarts[threadId] ?: return expandedAt
    return if (expandedAt[threadId] == start) expandedAt - threadId else expandedAt + (threadId to start)
}

/** The keys of [items] you can still act on. See [chatTimeline]. */
internal fun SessionScreenState.liveKeys(items: List<TimelineItem>): Set<String> {
    val listening = openPorts.mapTo(mutableSetOf()) { it.port }
    // A port that closed and opened again has a newer card. Only the newest one per port is live.
    val newestPortCards =
        items
            .filterIsInstance<TimelineItem.PortOpened>()
            .filter { it.port in listening }
            .associateBy { it.port }
            .values
            .map { it.key }
    val others =
        items
            .filter { item ->
                when (item) {
                    is TimelineItem.Notice -> item.kind == NoticeKind.AUTH_REQUIRED || item.isOpenPreview()
                    is TimelineItem.Tool -> item.approval != null
                    else -> false
                }
            }.map { it.key }
    return (newestPortCards + others).toSet()
}

private fun TimelineItem.Notice.isOpenPreview(): Boolean = kind == NoticeKind.PREVIEW && url != null

/**
 * The subagent threads to leave out of the tab row: those of an earlier conversation, unless you opened that
 * conversation.
 *
 * @param expandedAt for each thread whose earlier conversation you opened, the [SessionScreenState.conversationStarts]
 *   value it had then. A newer conversation folds it again.
 */
fun SessionScreenState.hiddenThreads(expandedAt: Map<String, Long>): Set<String> =
    earlierThreads
        .filterValues { owner -> expandedAt[owner] != conversationStarts[owner] }
        .keys

/** How many of these items, which are in seq order, come before [seq]. */
private fun List<TimelineItem>.countBefore(seq: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (this[middle].seq < seq) low = middle + 1 else high = middle
    }
    return low
}

private const val EARLIER_KEY = "earlier:"
