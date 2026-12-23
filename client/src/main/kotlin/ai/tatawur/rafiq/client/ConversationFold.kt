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
 * @param expanded true while you have the thread's earlier conversation open. View state only.
 * @param history the earlier conversations read back for [threadId] or for the thread that owns it, or null.
 */
fun SessionScreenState.chatTimeline(
    threadId: String,
    expanded: Boolean,
    history: EarlierHistory? = null,
): List<TimelineItem> {
    val items = timelines[threadId].orEmpty()
    val loaded = history?.takeIf { conversationStarts[it.threadId] == it.start }
    val shown =
        if (loaded != null && loaded.threadId != threadId) {
            merged(loaded.timelines[threadId].orEmpty(), items, items)
        } else {
            foldedTimeline(threadId, items, expanded, loaded)
        }
    // Keys are only unique within one item type, and the chat keys its rows by type and key: two rows with the same
    // ones would crash it. The reducer and the read never give two, so this guards against a log that does something
    // unforeseen, and keeps a message and a step that share an id.
    return shown.distinctBy { it.javaClass to it.key }
}

/** [items], the timeline of [threadId], with its earlier conversations folded into one row. See [chatTimeline]. */
private fun SessionScreenState.foldedTimeline(
    threadId: String,
    items: List<TimelineItem>,
    expanded: Boolean,
    loaded: EarlierHistory?,
): List<TimelineItem> {
    val start = conversationStarts[threadId] ?: Long.MIN_VALUE
    val live = liveKeys(items)
    // Cards that were live when their conversation ended stay in the timeline, and fold once they are not.
    val (stayed, current) = items.partition { it.seq < start && it.key !in live }
    val record = earlier[threadId] ?: EarlierFold()
    if (record.items == 0 && stayed.isEmpty()) return items
    val loading = expanded && loaded == null
    val row =
        TimelineItem.EarlierConversation(
            key = EARLIER_KEY + threadId,
            seq = minOf(record.firstSeq, stayed.firstOrNull()?.seq ?: Long.MAX_VALUE),
            threadId = threadId,
            messages = record.messages + stayed.count { it is TimelineItem.Message },
            expanded = expanded,
            loading = loading,
            notShown = if (expanded) loaded?.notShown ?: 0 else 0,
        )
    val shown = if (expanded) merged(loaded?.timelines?.get(threadId).orEmpty(), stayed, items) else emptyList()
    return listOf(row) + shown + current
}

/**
 * [read] from the cache and [kept] in the state, in `seq` order. An item read that the thread's [timeline] holds, by
 * type and key, is left out: the state's copy is the newer one, such as a step updated after its conversation ended.
 */
private fun merged(
    read: List<TimelineItem>,
    kept: List<TimelineItem>,
    timeline: List<TimelineItem>,
): List<TimelineItem> {
    if (read.isEmpty()) return kept
    val held = timeline.mapTo(mutableSetOf()) { it.javaClass to it.key }
    return (read.filter { (it.javaClass to it.key) !in held } + kept).sortedBy { it.seq }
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

private const val EARLIER_KEY = "earlier:"
