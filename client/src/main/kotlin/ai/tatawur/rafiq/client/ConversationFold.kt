package ai.tatawur.rafiq.client

/**
 * A thread's timeline as the chat shows it. Everything from before the thread's latest `conversation_started` folds
 * into one [TimelineItem.EarlierConversation] row at the top, so a new conversation starts on a clear screen and
 * nothing of the old one is lost. With [expanded] the earlier items follow that row, in their order.
 *
 * @param expanded true while you have the thread's earlier conversation open. View state only.
 */
fun SessionScreenState.chatTimeline(
    threadId: String,
    expanded: Boolean,
): List<TimelineItem> {
    val items = timelines[threadId].orEmpty()
    val start = conversationStarts[threadId] ?: Long.MIN_VALUE
    val (earlier, current) = items.partition { it.seq < start }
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
