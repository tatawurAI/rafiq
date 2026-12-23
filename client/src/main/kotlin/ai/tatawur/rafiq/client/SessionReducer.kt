@file:Suppress("TooManyFunctions") // One small step per event kind, each kept next to the rule it applies.

package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.client.web.WebUrl
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.TurnPhase
import kotlinx.collections.immutable.toPersistentMap

/** What happened when one event met a [SessionScreenState]. */
sealed interface Reduction {
    /** The state after the event. Unchanged unless the event was [Applied]. */
    val state: SessionScreenState

    /** The event was the next one in the log and is now part of [state]. */
    data class Applied(
        override val state: SessionScreenState,
    ) : Reduction

    /**
     * The event was already applied (`seq` at or below [SessionScreenState.lastSeq]) or belongs to
     * another session. Replays overlap, so this is normal.
     */
    data class Ignored(
        override val state: SessionScreenState,
    ) : Reduction

    /**
     * The event skips ahead of the next expected `seq`, so events are missing. Nothing was applied. The
     * caller reconnects with `after = state.lastSeq` and the bridge replays what was missed.
     */
    data class Gap(
        override val state: SessionScreenState,
        val receivedSeq: Long,
    ) : Reduction
}

/**
 * Folds a session's events into what the session view shows. Pure and total: it never throws, and an
 * event it cannot place becomes a notice or changes nothing.
 *
 * Events must arrive in `seq` order. A replay that repeats events changes nothing, and a gap is reported
 * as [Reduction.Gap] instead of being applied, so the state never holds a hole.
 */
object SessionReducer {
    /** Applies [event] to [state] if it is the next one for that session. */
    fun reduce(
        state: SessionScreenState,
        event: Event,
    ): Reduction =
        when {
            event.sessionId != state.sessionId || event.seq <= state.lastSeq -> {
                Reduction.Ignored(state)
            }

            event.seq > state.lastSeq + 1 -> {
                Reduction.Gap(state, event.seq)
            }

            else -> {
                val next = state.apply(event)
                // A new conversation lets items go but adds none, so it is no thread's activity.
                val active =
                    if (event.payload is EventPayload.ConversationStarted) {
                        next
                    } else {
                        next.withActivity(
                            state,
                            event.timestampMs,
                        )
                    }
                Reduction.Applied(active.copy(lastSeq = event.seq))
            }
        }

    /** Builds a session's state from its stored events, oldest first, stopping at the first gap. */
    fun fold(
        sessionId: String,
        events: Iterable<Event>,
    ): SessionScreenState = foldOnto(SessionScreenState(sessionId), events)

    /** Applies [events] to [state] in order, stopping at the first gap. */
    fun foldOnto(
        state: SessionScreenState,
        events: Iterable<Event>,
    ): SessionScreenState = events.fold(state) { folded, event -> reduce(folded, event).state }
}

/**
 * Marks each thread whose tab or timeline the event changed as active at [timestampMs]. Comparing the states keeps
 * this true for every event kind, including ones that reach a thread indirectly, such as an approval's badge.
 */
private fun SessionScreenState.withActivity(
    before: SessionScreenState,
    timestampMs: Long,
): SessionScreenState {
    if (threads === before.threads && timelines === before.timelines) return this
    val previous = if (threads === before.threads) null else before.threads.associateBy { it.id }
    // A timeline changes only by becoming a new list, so comparing references is enough and costs nothing per item.
    val touched =
        threads
            .filter { (previous != null && it != previous[it.id]) || timelines[it.id] !== before.timelines[it.id] }
            .map { it.id }
    return if (touched.isEmpty()) {
        this
    } else {
        copy(
            threadActivityMs = threadActivityMs.toPersistentMap().putAll(touched.associateWith { timestampMs }),
        )
    }
}

// Where items that belong on the main thread wait until the main thread's own event arrives. The
// bridge sends the main thread right after the session, so this is only for odd logs.
private const val NO_THREAD = ""

private fun SessionScreenState.apply(event: Event): SessionScreenState =
    when (val payload = event.payload) {
        is EventPayload.SessionUpdated -> copy(session = payload.session)
        is EventPayload.ThreadUpdated -> upsertThread(payload.thread)
        is EventPayload.Message -> upsertMessage(payload, event.seq)
        is EventPayload.MessageDelta -> appendDelta(payload, event.seq)
        is EventPayload.ToolCall -> upsertTool(payload, event.seq)
        is EventPayload.ApprovalRequest -> openApproval(payload)
        is EventPayload.ApprovalResolved -> resolveApproval(payload, event.seq)
        is EventPayload.StatusChanged -> changeStatus(payload)
        is EventPayload.TurnProgress -> trackProgress(payload)
        is EventPayload.PromptDelivery -> copy(deliveries = deliveries + (payload.clientId to payload))
        is EventPayload.ChatIncomplete, is EventPayload.ConversationStarted -> markThread(payload, event.seq)
        is EventPayload.AuthResolved, is EventPayload.PreviewEnded -> settleNotice(payload)
        else -> applyOutsideChat(payload, event.seq)
    }

/** An event about the session rather than its conversation: the open ports, or one that becomes a notice. */
private fun SessionScreenState.applyOutsideChat(
    payload: EventPayload,
    seq: Long,
): SessionScreenState =
    if (payload is EventPayload.SessionPortsChanged) changePorts(payload, seq) else putNotice(noticeFor(payload, seq))

/**
 * An event that ends what an earlier notice offered. A sign-in that is over leaves nothing to act on, so its card
 * goes, and its outcome is kept for a sign-in browser still open on it. A preview that ended stays in the history
 * as a line that no longer opens anything.
 */
private fun SessionScreenState.settleNotice(payload: EventPayload): SessionScreenState =
    when (payload) {
        is EventPayload.AuthResolved -> {
            removeNotice("auth:${payload.id}").copy(authOutcomes = authOutcomes + (payload.id to payload.outcome))
        }

        is EventPayload.PreviewEnded -> {
            closeNotice("preview:${payload.id}")
        }

        else -> {
            this
        }
    }

/** Keeps a notice where it is but takes away what tapping it opened. */
private fun SessionScreenState.closeNotice(key: String): SessionScreenState =
    changeTimelines { items ->
        val index = items.indexOfKey<TimelineItem.Notice>(key)
        val notice = items.getOrNull(index) as? TimelineItem.Notice
        if (notice == null) items else items.set(index, notice.copy(url = null))
    }

/** Takes a notice off whichever timeline holds it. */
private fun SessionScreenState.removeNotice(key: String): SessionScreenState =
    changeTimelines { items -> items.removeItems { it is TimelineItem.Notice && it.key == key } }

/**
 * Keeps only the latest list of open ports, and adds a card on the main thread for each port the list before it did
 * not hold. The first list of a session counts every port as new.
 */
private fun SessionScreenState.changePorts(
    payload: EventPayload.SessionPortsChanged,
    seq: Long,
): SessionScreenState {
    val known = openPorts.mapTo(mutableSetOf()) { it.port }
    val cards =
        payload.ports
            .filter { it.port !in known }
            .distinctBy { it.port }
            .map { TimelineItem.PortOpened("port:$seq:${it.port}", seq, it.port, it.label) }
    val next = copy(openPorts = payload.ports)
    return if (cards.isEmpty()) {
        next
    } else {
        next.updateTimeline(
            mainThread?.id ?: NO_THREAD,
        ) { items -> cards.fold(items) { timeline, card -> timeline.add(card) } }
    }
}

/** A turn that ends, or one whose phase this build does not know, leaves no progress line. */
private fun SessionScreenState.trackProgress(payload: EventPayload.TurnProgress): SessionScreenState =
    if (payload.phase == TurnPhase.IDLE) {
        copy(progress = progress - payload.threadId)
    } else {
        copy(progress = progress + (payload.threadId to payload))
    }

/** What the bridge says about a thread's conversation as a whole, rather than an item in it. */
private fun SessionScreenState.markThread(
    payload: EventPayload,
    seq: Long,
): SessionScreenState =
    when (payload) {
        is EventPayload.ChatIncomplete -> putChatIncomplete(payload, seq)
        is EventPayload.ConversationStarted -> startConversation(payload, seq)
        else -> this
    }

/**
 * A new conversation on a thread. The subagent threads it has so far, with theirs in turn, belong to the conversation
 * that ended. The items of the thread and of those subagents are let go of, except the cards you can still act on,
 * and [SessionScreenState.earlier] keeps what they held: the fold then holds only the current conversation, and the
 * earlier ones are read from the cache when you open their row (ADR 0023).
 */
private fun SessionScreenState.startConversation(
    payload: EventPayload.ConversationStarted,
    seq: Long,
): SessionScreenState {
    val ended = subagentsOf(payload.threadId)
    val record = earlier[payload.threadId] ?: EarlierFold()
    var items = record.items
    var messages = record.messages
    var firstSeq = record.firstSeq
    var kept = timelines.toPersistentMap()
    for (threadId in ended + payload.threadId) {
        val timeline = timelines[threadId]?.let { Timeline.of(it) } ?: Timeline.EMPTY
        val live = liveKeys(timeline)
        val (stay, gone) = timeline.partition { it.key in live }
        if (gone.isNotEmpty()) {
            items += gone.size
            if (threadId == payload.threadId) {
                messages += gone.count { it is TimelineItem.Message }
                firstSeq = minOf(firstSeq, gone.minOf { it.seq })
            }
            kept = kept.put(threadId, Timeline.of(stay))
        }
    }
    return copy(
        timelines = kept,
        conversationStarts = conversationStarts + (payload.threadId to seq),
        earlierThreads = earlierThreads + ended.associateWith { payload.threadId },
        earlier = earlier + (payload.threadId to EarlierFold(items, messages, firstSeq, record.starts + seq)),
    )
}

/** The subagent threads of [threadId], with theirs in turn. */
internal fun SessionScreenState.subagentsOf(threadId: String): Set<String> {
    val found = mutableSetOf<String>()
    var parents = setOf(threadId)
    while (parents.isNotEmpty()) {
        val children =
            threads
                .filter { it.kind == ThreadKind.SUBAGENT && it.parentThreadId in parents && it.id !in found }
                .mapTo(mutableSetOf()) { it.id }
        found += children
        parents = children
    }
    return found
}

/** One note per turn that may be incomplete, on the thread it is about. */
private fun SessionScreenState.putChatIncomplete(
    payload: EventPayload.ChatIncomplete,
    seq: Long,
): SessionScreenState =
    putNotice(
        TimelineItem.Notice("incomplete:$seq", seq, NoticeKind.CHAT_INCOMPLETE, payload.reason, null),
        threadId = payload.threadId,
    )

/**
 * The notice line for an event that is not part of a conversation. [TimelineItem.Notice.text] carries
 * only the event's own words (provider and code, label, path, or type), and the screen adds the
 * sentence around them in the user's language.
 */
private fun noticeFor(
    payload: EventPayload,
    seq: Long,
): TimelineItem.Notice =
    when (payload) {
        is EventPayload.AuthRequired -> {
            TimelineItem.Notice(
                "auth:${payload.id}",
                seq,
                NoticeKind.AUTH_REQUIRED,
                payload.code?.let { "${payload.provider}: $it" } ?: payload.provider,
                payload.url,
                NoticeDetail.SignIn(
                    authId = payload.id,
                    provider = payload.provider,
                    kind = payload.kind,
                    host = WebUrl.parse(payload.url)?.takeIf { !it.hasUserInfo }?.host,
                    code = payload.code,
                    callbackPort = payload.callbackPort,
                ),
            )
        }

        is EventPayload.PreviewAvailable -> {
            TimelineItem.Notice(
                "preview:${payload.id}",
                seq,
                NoticeKind.PREVIEW,
                payload.label,
                payload.url,
                NoticeDetail.Preview(payload.id, payload.label, payload.port),
            )
        }

        is EventPayload.FileChanged -> {
            TimelineItem.Notice("file:$seq", seq, NoticeKind.FILE_CHANGED, fileText(payload), null)
        }

        is EventPayload.Unknown -> {
            TimelineItem.Notice("event:$seq", seq, NoticeKind.UNKNOWN_EVENT, payload.type ?: "unknown", null)
        }

        // The conversation kinds never get here. Should one be added without a case, show its kind.
        is EventPayload.Known -> {
            TimelineItem.Notice("event:$seq", seq, NoticeKind.UNKNOWN_EVENT, payload::class.simpleName.orEmpty(), null)
        }
    }

private fun fileText(payload: EventPayload.FileChanged): String =
    if (payload.changeType == FileChangeKind.UNKNOWN) {
        payload.path
    } else {
        "${payload.path} (${payload.changeType.name.lowercase()})"
    }

private fun SessionScreenState.upsertThread(thread: AgentThread): SessionScreenState {
    val tab =
        ThreadTab(
            id = thread.id,
            parentThreadId = thread.parentThreadId,
            kind = thread.kind,
            title = thread.title,
            status = thread.status,
            openApprovals = openApprovals.count { it.threadId == thread.id },
        )
    val index = threads.indexOfFirst { it.id == thread.id }
    val updated = if (index < 0) threads + tab else threads.replaceAt(index, tab)
    // A subagent of an ended conversation that works again, such as a resumed one or a reused id, is current again.
    val active = thread.status == AgentState.WORKING || thread.status == AgentState.WAITING_ON_YOU
    // sortedBy is stable, so the other threads keep the order they first appeared in.
    val next =
        copy(
            threads = updated.sortedBy { if (it.kind == ThreadKind.MAIN) 0 else 1 },
            earlierThreads = if (active) earlierThreads - thread.id else earlierThreads,
        )
    return if (thread.kind == ThreadKind.MAIN) next.adoptOrphans(thread.id).mirrorMain(thread.id) else next
}

/** Moves items that arrived before the main thread onto it, in `seq` order. */
private fun SessionScreenState.adoptOrphans(mainThreadId: String): SessionScreenState {
    val orphans = timelines[NO_THREAD] ?: return this
    val merged = (timelines[mainThreadId].orEmpty() + orphans).sortedBy { it.seq }
    return copy(timelines = timelines.toPersistentMap().remove(NO_THREAD).put(mainThreadId, Timeline.of(merged)))
}

private fun SessionScreenState.upsertMessage(
    payload: EventPayload.Message,
    seq: Long,
): SessionScreenState =
    updateTimeline(payload.threadId) { items ->
        val index = items.indexOfKey<TimelineItem.Message>(payload.id)
        val current = items.getOrNull(index) as? TimelineItem.Message
        if (current == null) {
            items.add(TimelineItem.Message(payload.id, seq, payload.role, payload.content, payload.isStreaming))
        } else {
            items.set(
                index,
                current.copy(role = payload.role, blocks = payload.content, isStreaming = payload.isStreaming),
            )
        }
    }

private fun SessionScreenState.appendDelta(
    payload: EventPayload.MessageDelta,
    seq: Long,
): SessionScreenState =
    updateTimeline(payload.threadId) { items ->
        val index = items.indexOfKey<TimelineItem.Message>(payload.messageId)
        val current = items.getOrNull(index) as? TimelineItem.Message
        when {
            // A delta without its first snapshot: show the text rather than drop it.
            current == null -> {
                items.add(
                    TimelineItem.Message(
                        payload.messageId,
                        seq,
                        MessageRole.AGENT,
                        listOf(ContentBlock.Markdown(payload.text)),
                        isStreaming = true,
                    ),
                )
            }

            // The final snapshot already replaced the streamed text, so a late delta would double it.
            !current.isStreaming -> {
                items
            }

            else -> {
                items.set(index, current.copy(blocks = current.blocks.appendText(payload.text)))
            }
        }
    }

private fun List<ContentBlock>.appendText(text: String): List<ContentBlock> {
    val index = indexOfLast { it is ContentBlock.Text || it is ContentBlock.Markdown }
    return when (val block = getOrNull(index)) {
        is ContentBlock.Text -> replaceAt(index, ContentBlock.Text(block.text + text))
        is ContentBlock.Markdown -> replaceAt(index, ContentBlock.Markdown(block.markdown + text))
        else -> this + ContentBlock.Markdown(text)
    }
}

private fun SessionScreenState.upsertTool(
    payload: EventPayload.ToolCall,
    seq: Long,
): SessionScreenState {
    // An approval can name a tool call this state has not seen yet. It learns its thread now.
    val waiting =
        if (openApprovals.none { it.toolCallId == payload.id }) {
            openApprovals
        } else {
            openApprovals.map { if (it.toolCallId == payload.id) it.copy(threadId = payload.threadId) else it }
        }
    val approval = waiting.lastOrNull { it.toolCallId == payload.id }
    return updateTimeline(payload.threadId) { items ->
        val index = items.indexOfKey<TimelineItem.Tool>(payload.id)
        val current = items.getOrNull(index) as? TimelineItem.Tool
        val tool =
            TimelineItem.Tool(
                key = payload.id,
                seq = current?.seq ?: seq,
                kind = payload.kind,
                inputSummary = payload.inputSummary,
                output = payload.output,
                status = payload.status,
                approval = approval,
            )
        if (current == null) items.add(tool) else items.set(index, tool)
    }.withApprovals(waiting)
}

private fun SessionScreenState.openApproval(payload: EventPayload.ApprovalRequest): SessionScreenState {
    val threadId =
        timelines.entries
            .firstOrNull { (_, items) -> Timeline.of(items).indexOfKey<TimelineItem.Tool>(payload.toolCallId) >= 0 }
            ?.key
    val card = payload.toCard(sessionId, threadId)
    val index = openApprovals.indexOfFirst { it.id == card.id }
    val approvals = if (index < 0) openApprovals + card else openApprovals.replaceAt(index, card)
    return mapTools { tool -> if (tool.key == card.toolCallId) tool.copy(approval = card) else tool }
        .withApprovals(approvals)
}

/**
 * Removes an answered approval. One that went back to the desk ([ApprovalOutcome.ASK_AT_DESK]) leaves a
 * note in its place, so the card does not just vanish while you were reading it.
 */
private fun SessionScreenState.resolveApproval(
    payload: EventPayload.ApprovalResolved,
    seq: Long,
): SessionScreenState {
    val card = openApprovals.firstOrNull { it.id == payload.id }
    val resolved =
        mapTools { tool -> if (tool.approval?.id == payload.id) tool.copy(approval = null) else tool }
            .withApprovals(openApprovals.filterNot { it.id == payload.id })
    if (payload.outcome != ApprovalOutcome.ASK_AT_DESK || card == null) return resolved
    val notice = TimelineItem.Notice("desk:${payload.id}", seq, NoticeKind.ASK_AT_DESK, card.description, null)
    return resolved.putNotice(notice, threadId = card.threadId)
}

private fun SessionScreenState.changeStatus(payload: EventPayload.StatusChanged): SessionScreenState {
    val threadId = payload.threadId ?: return copy(session = session?.copy(status = payload.state))
    return copy(threads = threads.map { if (it.id == threadId) it.copy(status = payload.state) else it })
        .mirrorMain(threadId)
}

/**
 * The session's status is its main thread's status, because real agents report status per thread only.
 * The bridge applies the same rule to the session row it serves in `GET /sessions/summaries`, so the
 * header, the list and the summaries agree.
 */
private fun SessionScreenState.mirrorMain(threadId: String): SessionScreenState {
    val main = mainThread?.takeIf { it.id == threadId } ?: return this
    return copy(session = session?.copy(status = main.status))
}

private fun SessionScreenState.putNotice(
    notice: TimelineItem.Notice,
    threadId: String? = null,
): SessionScreenState =
    updateTimeline(threadId?.takeIf { id -> threads.any { it.id == id } } ?: mainThread?.id ?: NO_THREAD) { items ->
        val index = items.indexOfKey<TimelineItem.Notice>(notice.key)
        val current = items.getOrNull(index) as? TimelineItem.Notice
        // A notice sent again, such as a sign-in with a new code, keeps its place.
        if (current == null) items.add(notice) else items.set(index, notice.copy(seq = current.seq))
    }

/**
 * Sets the open approvals and keeps every tab's badge count in step with them. A tab whose count stays the same stays
 * the same object, and so does the state when nothing changed, since this runs for every tool call.
 */
private fun SessionScreenState.withApprovals(approvals: List<ApprovalCard>): SessionScreenState {
    if (approvals === openApprovals) return this
    val tabs =
        threads.map { tab ->
            val count = approvals.count { it.threadId == tab.id }
            if (count == tab.openApprovals) tab else tab.copy(openApprovals = count)
        }
    return copy(openApprovals = approvals, threads = if (tabs == threads) threads else tabs)
}

/** Changes one thread's timeline. A change that returns the same timeline leaves the state as it was. */
private fun SessionScreenState.updateTimeline(
    threadId: String,
    change: (Timeline) -> Timeline,
): SessionScreenState {
    val items = timelines[threadId]?.let { Timeline.of(it) }
    val changed = change(items ?: Timeline.EMPTY)
    return if (changed === items) this else copy(timelines = timelines.toPersistentMap().put(threadId, changed))
}

/** Changes every timeline, keeping each one that [change] leaves as it was. */
private fun SessionScreenState.changeTimelines(change: (Timeline) -> Timeline): SessionScreenState {
    var next = timelines.toPersistentMap()
    var any = false
    for ((threadId, items) in timelines) {
        val timeline = Timeline.of(items)
        val changed = change(timeline)
        if (changed !== timeline) {
            next = next.put(threadId, changed)
            any = true
        }
    }
    return if (any) copy(timelines = next) else this
}

private fun SessionScreenState.mapTools(change: (TimelineItem.Tool) -> TimelineItem.Tool): SessionScreenState =
    changeTimelines { items -> items.mapItems { if (it is TimelineItem.Tool) change(it) else it } }

private fun <T> List<T>.replaceAt(
    index: Int,
    value: T,
): List<T> = toMutableList().also { it[index] = value }
