package ai.tatawur.rafiq.client

/**
 * A thread's timeline as the chat shows it. Everything from before the thread's latest `conversation_started` folds
 * into one [TimelineItem.EarlierConversation] row at the top, so a new conversation starts on a clear screen and
 * nothing of the old one is lost. With [expanded] the earlier items follow that row, in their order.
 *
 * A card you can still act on stays out of the fold, because it is about the session, not the conversation: a
 * port that still listens, a preview still open, a sign-in still waiting, and a step whose approval still waits.
 *
 * @param expanded true while you have the thread's earlier conversation open. View state only.
 */
fun SessionScreenState.chatTimeline(
    threadId: String,
    expanded: Boolean,
): List<TimelineItem> {
    val items = timelines[threadId].orEmpty()
    val start = conversationStarts[threadId] ?: Long.MIN_VALUE
    val live = liveKeys(items)
    val (earlier, current) = items.partition { it.seq < start && it.key !in live }
    if (earlier.isEmpty()) return items
    val row =
        TimelineItem.EarlierConversation(
            key = EARLIER_KEY + threadId,
            seq = earlier.first().seq,
            threadId = threadId,
            messages = earlier.count { it is TimelineItem.Message },
            expanded = expanded,
        )
    return listOf(row) + (if (expanded) earlier else emptyList()) + current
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
private fun SessionScreenState.liveKeys(items: List<TimelineItem>): Set<String> {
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
