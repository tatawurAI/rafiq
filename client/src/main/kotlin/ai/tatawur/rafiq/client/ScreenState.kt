package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ApprovalDetail
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One row of the session list.
 *
 * @property lastLine the preview line under the title, or null when the session has no messages yet.
 * @property openApprovals what the row's inline approve and deny buttons act on, oldest first.
 */
data class SessionListItem(
    val session: Session,
    val lastLine: String?,
    val openApprovals: List<ApprovalCard>,
) {
    /** True when the row belongs under the "needs you" filter. */
    val needsYou: Boolean
        get() = openApprovals.isNotEmpty() || session.status == AgentState.WAITING_ON_YOU
}

/**
 * An approval waiting on you, until its `approval_resolved` event arrives.
 *
 * @property threadId the thread of the tool call it belongs to, or null when that call is not known.
 * @property options in display order: allow once, allow always, deny, then unknown kinds.
 * @property detail the full text being approved and the rule "allow for this session" adds, or null when
 *   the agent gave neither. The card then shows [description]. See [ApprovalText].
 * @property questions the questions the agent asks, or null for a permission. A set is answered as a whole with
 *   [ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION]; one question with a single choice by its options.
 */
@Serializable
data class ApprovalCard(
    @SerialName("id") val id: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("thread_id") val threadId: String?,
    @SerialName("tool_call_id") val toolCallId: String,
    @SerialName("description") val description: String,
    @SerialName("options") val options: List<ApprovalOption>,
    @SerialName("expires_at_ms") val expiresAtMs: Long?,
    @SerialName("detail") val detail: ApprovalDetail? = null,
    @SerialName("questions") val questions: List<ApprovalQuestion>? = null,
) {
    /** True when the questions are answered as one set, on a screen that shows them, never by a single button. */
    val answersAsSet: Boolean get() = questions != null && options.any { it.id == QUESTION_ANSWERS_OPTION }

    companion object {
        private val kindOrder =
            listOf(ApprovalOptionKind.ALLOW_ONCE, ApprovalOptionKind.ALLOW_ALWAYS, ApprovalOptionKind.DENY)

        /** Sorts options into display order, keeping the agent's order within a kind. */
        fun ordered(options: List<ApprovalOption>): List<ApprovalOption> =
            options.sortedBy { option -> kindOrder.indexOf(option.kind).takeIf { it >= 0 } ?: kindOrder.size }
    }
}

/**
 * A thread as a tab in the session view.
 *
 * @property openApprovals how many approvals on this thread wait on you, for the tab's badge.
 */
@Serializable
data class ThreadTab(
    @SerialName("id") val id: String,
    @SerialName("parent_thread_id") val parentThreadId: String?,
    @SerialName("kind") val kind: ThreadKind,
    @SerialName("title") val title: String,
    @SerialName("status") val status: AgentState,
    @SerialName("open_approvals") val openApprovals: Int,
)

/**
 * Everything the session view shows for one session.
 *
 * @property session null until the session's first `session_updated` event is cached.
 * @property threads the main thread first, then the others in the order they first appeared.
 * @property timelines each thread's items keyed by thread id, oldest first. Events without a thread
 *   (sign-ins, previews, file changes, unknown kinds) go on the main thread.
 * @property openApprovals every approval still waiting on you, oldest first. The view pins the newest.
 * @property lastSeq the newest event `seq` applied. The socket resumes after it.
 * @property progress what each thread's running turn is doing, keyed by thread id. A thread with no turn
 *   running has no entry.
 * @property deliveries the latest delivery state of each prompt you sent, keyed by its client id.
 * @property authOutcomes how each sign-in that went away ended, keyed by its auth id. Its card is gone by then,
 *   and an open sign-in browser reads the outcome here.
 * @property openPorts the ports the session listens on now, from its latest `session_ports_changed`, in your
 *   server's order. Empty until the first one arrives.
 * @property threadActivityMs each thread's last activity, keyed by thread id: the `ts_ms` of the newest event that
 *   changed its tab or its timeline, in your server's milliseconds since the Unix epoch. The thread tabs use it to
 *   leave out subagents that finished a while ago.
 * @property conversationStarts the `seq` of each thread's latest `conversation_started`, keyed by thread id. Items
 *   of that thread from before it belong to an earlier conversation, and [chatTimeline] folds them.
 * @property earlierThreads the subagent threads of an earlier conversation, each mapped to the thread whose
 *   conversation started it. The tab row leaves them out until you open that earlier conversation.
 * @property earlier what each thread's earlier conversations held, keyed by thread id. Their items are not kept in
 *   [timelines]: a new conversation lets them go, and opening its row reads them from the cache (ADR 0023).
 */
@Serializable
data class SessionScreenState(
    @SerialName("session_id") val sessionId: String,
    @SerialName("session") val session: Session? = null,
    @SerialName("threads") val threads: List<ThreadTab> = emptyList(),
    @SerialName("timelines") val timelines: Map<String, List<TimelineItem>> = emptyMap(),
    @SerialName("open_approvals") val openApprovals: List<ApprovalCard> = emptyList(),
    @SerialName("last_seq") val lastSeq: Long = 0,
    @SerialName("progress") val progress: Map<String, EventPayload.TurnProgress> = emptyMap(),
    @SerialName("deliveries") val deliveries: Map<String, EventPayload.PromptDelivery> = emptyMap(),
    @SerialName("auth_outcomes") val authOutcomes: Map<String, AuthOutcome> = emptyMap(),
    @SerialName("open_ports") val openPorts: List<OpenPort> = emptyList(),
    @SerialName("thread_activity_ms") val threadActivityMs: Map<String, Long> = emptyMap(),
    @SerialName("conversation_starts") val conversationStarts: Map<String, Long> = emptyMap(),
    @SerialName("earlier_threads") val earlierThreads: Map<String, String> = emptyMap(),
    @SerialName("earlier") val earlier: Map<String, EarlierFold> = emptyMap(),
) {
    /** The main thread, once its `thread_updated` event has arrived. Prompts go to it. */
    val mainThread: ThreadTab?
        get() = threads.firstOrNull { it.kind == ThreadKind.MAIN }

    /**
     * The subagent threads working now, in tab order. The main thread shows how many there are and opens the
     * first, so you can see work going on that the main thread's own timeline does not show.
     */
    val workingSubagents: List<ThreadTab>
        get() = threads.filter { it.kind == ThreadKind.SUBAGENT && it.status == AgentState.WORKING }

    /**
     * Whether the composer may send. A session in tmux always may: the bridge's send guard decides, holds a
     * prompt while the agent is busy and refuses with a reason when it is not safe to type. Any other session
     * may not while its main thread works, because the bridge answers a prompt then with 409.
     */
    val canPrompt: Boolean
        get() =
            if (session?.terminal == true) {
                true
            } else {
                mainThread?.let { it.status != AgentState.WORKING } ?: false
            }
}

/**
 * What a thread's earlier conversations held when a new one let their items go (ADR 0023). The live cards among
 * them stay in the timeline, so this counts only the items that went.
 *
 * @property items how many items went, the thread's own and its earlier subagents'.
 * @property messages how many of the thread's own items that went are messages, for the row's count.
 * @property firstSeq the `seq` of the oldest item that went, the thread's own or its earlier subagents', or
 *   [Long.MAX_VALUE] for none.
 * @property starts the `seq` of each `conversation_started` on the thread, oldest first. An earlier conversation runs
 *   from one start, or from the start of the log, up to the next.
 */
@Serializable
data class EarlierFold(
    @SerialName("items") val items: Int = 0,
    @SerialName("messages") val messages: Int = 0,
    @SerialName("first_seq") val firstSeq: Long = Long.MAX_VALUE,
    @SerialName("starts") val starts: List<Long> = emptyList(),
)

/**
 * A thread's earlier conversations as read back from the cache when you open their row. The view holds it while the
 * row is open and lets it go when the row folds.
 *
 * @property threadId the thread whose row was opened.
 * @property start the thread's [SessionScreenState.conversationStarts] it was read for. A newer conversation makes it
 *   stale.
 * @property timelines the earlier items of the thread and of its subagents, keyed by thread id, oldest first.
 * @property notShown how many of the thread's earlier messages the window leaves out, older and newer, or all of them
 *   when the cache could not be read.
 * @property fromSeq where the window starts: the items created from this `seq` on are in it.
 * @property untilSeq where the window ends: the items created before this `seq` are in it. [start] when it reaches
 *   the current conversation.
 * @property newerHidden how many of [notShown] are newer than the window: "Load older" let them go to stay within
 *   the phone's memory, and "Load newer" reads them again.
 * @property hasOlder true when earlier items than the window's, of the thread or its subagents, are left to read.
 * @property failed the way the last page read went when it could not read the cache. The window is as it was.
 */
data class EarlierHistory(
    val threadId: String,
    val start: Long,
    val timelines: Map<String, List<TimelineItem>>,
    val notShown: Int,
    val fromSeq: Long = 0,
    val untilSeq: Long = start,
    val newerHidden: Int = 0,
    val hasOlder: Boolean = false,
    val failed: EarlierPage? = null,
) {
    // The chat's view of this window, per thread, built once: a window never changes, so a streamed event in the
    // current conversation does not sort or copy it again. Not part of equality.
    internal val views = java.util.concurrent.ConcurrentHashMap<String, EarlierView>()

    /** True when the window ends before the current conversation, so there are newer items to read again. */
    val hasNewer: Boolean get() = untilSeq < start

    /** How many of [notShown] are older than the window. */
    val olderHidden: Int get() = (notShown - newerHidden).coerceAtLeast(0)
}

/** Which way a read of an open earlier conversation's window goes: "Load older" or "Load newer". */
enum class EarlierPage { OLDER, NEWER }

/**
 * One entry in a thread's timeline. An item keeps its place when a later event with the same [key]
 * replaces it.
 *
 * @property seq the `seq` of the event that first created the item.
 */
@Serializable
sealed interface TimelineItem {
    val key: String
    val seq: Long

    /** A chat bubble. A repeated message id replaces the bubble's content. */
    @Serializable
    @SerialName("message")
    data class Message(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("role") val role: MessageRole,
        @SerialName("blocks") val blocks: List<ContentBlock>,
        @SerialName("is_streaming") val isStreaming: Boolean,
    ) : TimelineItem

    /** A collapsible tool-call card. [approval] is set while an approval for this call is open. */
    @Serializable
    @SerialName("tool")
    data class Tool(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("kind") val kind: ToolCallKind,
        @SerialName("input_summary") val inputSummary: String,
        @SerialName("output") val output: String?,
        @SerialName("status") val status: ToolCallStatus,
        @SerialName("approval") val approval: ApprovalCard?,
    ) : TimelineItem

    /**
     * Anything else worth a line: a sign-in request, a preview, a file change, or an event kind this
     * build does not know, shown as plain text.
     *
     * @property url what tapping the notice opens, when it opens something.
     * @property detail what a sign-in or preview card needs beyond the line, or null for other notices.
     */
    @Serializable
    @SerialName("notice")
    data class Notice(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("kind") val kind: NoticeKind,
        @SerialName("text") val text: String,
        @SerialName("url") val url: String?,
        @SerialName("detail") val detail: NoticeDetail? = null,
    ) : TimelineItem

    /**
     * The earlier conversations of a thread, folded into one row of the chat. Only [chatTimeline] makes one: it
     * is a view of the timeline, never part of [SessionScreenState.timelines].
     *
     * @property threadId the thread it belongs to.
     * @property messages how many messages the earlier conversations hold.
     * @property expanded true while you have it open, with the earlier items following it.
     * @property loading true while it is open and its items, or a page of older ones, are being read from the cache.
     * @property notShown how many of its messages before the open window are not shown. See
     *   [EarlierHistory.olderHidden].
     * @property hasOlder true when the open row can read older items than it shows, with "Load older".
     * @property failed true when the last "Load older" could not read the cache.
     */
    @Serializable
    @SerialName("earlier_conversation")
    data class EarlierConversation(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("thread_id") val threadId: String,
        @SerialName("messages") val messages: Int,
        @SerialName("expanded") val expanded: Boolean,
        @SerialName("loading") val loading: Boolean = false,
        @SerialName("not_shown") val notShown: Int = 0,
        @SerialName("has_older") val hasOlder: Boolean = false,
        @SerialName("failed") val failed: Boolean = false,
    ) : TimelineItem

    /**
     * The end of an open earlier conversation's window when "Load older" let its newest items go, with "Load newer"
     * to read them again. Only [chatTimeline] makes one, after the window's items.
     *
     * @property threadId the thread whose earlier conversation it ends.
     * @property notShown how many of its messages after the window are not shown. See [EarlierHistory.newerHidden].
     * @property loading true while they are being read.
     * @property failed true when the last "Load newer" could not read the cache.
     */
    @Serializable
    @SerialName("earlier_newer")
    data class EarlierNewer(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("thread_id") val threadId: String,
        @SerialName("not_shown") val notShown: Int,
        @SerialName("loading") val loading: Boolean = false,
        @SerialName("failed") val failed: Boolean = false,
    ) : TimelineItem

    /**
     * A port the session started listening on, with a way to open it. Added once each time the port appears in
     * [SessionScreenState.openPorts] after being absent, so a port that closes and opens again gets a new card.
     *
     * @property label what is listening, as `<command name> on port <n>`. Untrusted text, shown as plain text.
     */
    @Serializable
    @SerialName("port_opened")
    data class PortOpened(
        @SerialName("key") override val key: String,
        @SerialName("seq") override val seq: Long,
        @SerialName("port") val port: Int,
        @SerialName("label") val label: String,
    ) : TimelineItem
}

/** The fields of a sign-in or preview event that its card and its in-app browser act on. */
@Serializable
sealed interface NoticeDetail {
    /**
     * From an `auth_required` event.
     *
     * @property host the host of the sign-in URL, as the card names it before the browser opens. Null when the
     *   URL has none the app can read, and the card then offers nothing to open.
     * @property code the code to enter, for a device-code flow.
     * @property callbackPort the port the sign-in browser intercepts, for a redirect flow.
     */
    @Serializable
    @SerialName("sign_in")
    data class SignIn(
        @SerialName("auth_id") val authId: String,
        @SerialName("provider") val provider: String,
        @SerialName("kind") val kind: AuthKind,
        @SerialName("host") val host: String?,
        @SerialName("code") val code: String?,
        @SerialName("callback_port") val callbackPort: Int?,
    ) : NoticeDetail

    /**
     * From a `preview_available` event. Whether it can still be opened is [TimelineItem.Notice.url] being set.
     *
     * @property label untrusted text from the process name. Shown as plain text only.
     * @property port the dev server's port on your server.
     */
    @Serializable
    @SerialName("preview")
    data class Preview(
        @SerialName("preview_id") val previewId: String,
        @SerialName("label") val label: String,
        @SerialName("port") val port: Int,
    ) : NoticeDetail
}

/** What a [TimelineItem.Notice] reports. */
@Serializable
enum class NoticeKind {
    @SerialName("auth_required")
    AUTH_REQUIRED,

    @SerialName("preview")
    PREVIEW,

    @SerialName("file_changed")
    FILE_CHANGED,

    @SerialName("unknown_event")
    UNKNOWN_EVENT,

    /** Nobody answered an approval from a phone in time, so it went back to the desk. Text: the request. */
    @SerialName("ask_at_desk")
    ASK_AT_DESK,

    /** Chat may be missing part of a turn. Terminal shows all of it. Text: the bridge's reason code. */
    @SerialName("chat_incomplete")
    CHAT_INCOMPLETE,
}
