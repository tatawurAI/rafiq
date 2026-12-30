package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EarlierFold
import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.EchoState
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.PromptEcho
import ai.tatawur.rafiq.client.SentPrompt
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.chatTimeline
import ai.tatawur.rafiq.client.earlierExpanded
import ai.tatawur.rafiq.client.hasUserMessage
import ai.tatawur.rafiq.client.heldBytes
import ai.tatawur.rafiq.client.hiddenThreads
import ai.tatawur.rafiq.client.promptEchoes
import ai.tatawur.rafiq.client.serverNowMs
import ai.tatawur.rafiq.client.terminal.Scrollback
import ai.tatawur.rafiq.client.threadTabRow
import ai.tatawur.rafiq.client.toggleEarlier
import ai.tatawur.rafiq.client.web.LinkOpener
import ai.tatawur.rafiq.client.web.PreviewAddress
import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.client.web.parsePreviewAddress
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.SendRefusal
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * Everything the session view shows.
 *
 * @property isLoaded false while the session's history loads after you open it. The view then shows a loading
 *   state, and draws the timeline once it is true. It stays true for the life of the view model, also when the
 *   session catches up after the app was in the background: the repository never goes back to loading.
 * @property showProgress true once a load has taken long enough to show a spinner. A quick load shows none.
 * @property catchingUp true while the chat shows from the cache because your server has not yet confirmed it is
 *   current (ADR 0025). It may be behind, so approvals, sign-ins and port and preview actions are off until then.
 * @property selectedThread the open tab: the one you picked while it exists, otherwise the main thread.
 * @property tabs the thread tabs the row shows, by [threadTabRow]: active, open or recent threads.
 * @property earlierTabs how many threads wait behind the "earlier" tab, or zero for no such tab.
 * @property timeline the selected thread's items, oldest first, with its earlier conversations folded into one row
 *   by [chatTimeline].
 * @property rows [timeline] as the chat list draws it, with runs of steps grouped by [groupSteps]. The view model
 *   builds both off the main thread, so the screen only draws them. A copy with a new [timeline] needs new rows too.
 * @property pinned the newest open approval, pinned above the composer.
 * @property pinnedRow the index in [rows] of the card that carries [pinned], or -1 when none does. Found off the main
 *   thread, so the screen does not look through the rows each time the state changes.
 * @property sending true while a prompt is on its way. The draft stays until the bridge takes it.
 * @property scrollToKey a timeline item the list should bring into view once, after "Jump to it", "Load older" or
 *   "Load newer".
 * @property echoes prompts you sent to a session in tmux that the agent does not have yet, oldest first.
 * @property refusal why your server would not type the last prompt, shown in the composer. The draft stays.
 * @property offerHooks true when Chat for this session needs the reader's hooks and you have not set them
 *   up, so the screen offers the hook setup.
 * @property draftVersion changes each time the draft changes other than by typing, such as dictation or a send
 *   clearing it, so the composer knows to show the new draft.
 * @property attachment the image you pasted or picked for the next prompt, or null. One per prompt for now.
 * @property preparingImage true while an image you just pasted or picked is being read and re-encoded.
 * @property previewToOpen a preview the screen should open once in the preview browser, after you tapped Open on a
 *   port, and then report with [SessionViewModel.previewOpened].
 * @property closePrompt every preview slot is in use, and the screen asks whether to close one to open a port.
 * @property previews the Previews sheet while it shows, or null when it does not.
 */
data class SessionUiState(
    val screen: SessionScreenState,
    val isLoaded: Boolean = false,
    val showProgress: Boolean = false,
    val catchingUp: Boolean = false,
    val selectedThread: ThreadTab? = null,
    val tabs: List<ThreadTab> = emptyList(),
    val earlierTabs: Int = 0,
    val timeline: List<TimelineItem> = emptyList(),
    val rows: List<TimelineRow> = emptyList(),
    val pinned: ApprovalCard? = null,
    val pinnedRow: Int = -1,
    val draft: String = "",
    val sending: Boolean = false,
    val answering: Set<String> = emptySet(),
    val feedback: Feedback? = null,
    val connection: ConnectionState = ConnectionState.Connecting,
    val scrollToKey: String? = null,
    val echoes: List<PromptEcho> = emptyList(),
    val refusal: ComposerRefusal? = null,
    val offerHooks: Boolean = false,
    val draftVersion: Int = 0,
    val attachment: PreparedImage? = null,
    val preparingImage: Boolean = false,
    val previewToOpen: PreviewToOpen? = null,
    val closePrompt: ClosePreviewPrompt? = null,
    val previews: PreviewsSheetState? = null,
) {
    /** The selected thread's running turn, for the progress line, or null when none runs. */
    val progress: EventPayload.TurnProgress?
        get() = selectedThread?.let { screen.progress[it.id] }

    /** True for a session in tmux, which has Chat through hooks and a send guard on your server. */
    val inTmux: Boolean
        get() = screen.session?.terminal == true

    /** Prompts and quick replies are accepted only while the main thread is not working. */
    val canPrompt: Boolean
        get() = screen.canPrompt && !sending

    /** A draft or an image waits in the composer, which leaving the screen would lose. */
    val hasUnsent: Boolean
        get() = draft.isNotBlank() || attachment != null

    /** There is something to send, a draft or an image, and nothing still being prepared. */
    val canSend: Boolean
        get() = canPrompt && !preparingImage && (draft.isNotBlank() || attachment != null)

    /** Whether the main thread has any message yet. A session without one has not run a turn. */
    val mainHasMessages: Boolean
        get() =
            screen.mainThread?.let { main ->
                screen.timelines[main.id].orEmpty().any { it is TimelineItem.Message } ||
                    (screen.earlier[main.id]?.messages ?: 0) > 0
            } == true

    /** The main thread can be stopped, for the "Stop" quick reply. */
    val canStopMain: Boolean
        get() = screen.mainThread?.status == AgentState.WORKING
}

/** What a quick-reply chip does. */
sealed interface QuickReply {
    /** Sends [text] as a prompt, as if you had typed it. */
    data class Prompt(
        val text: String,
    ) : QuickReply

    /** Stops the main thread's running turn. */
    data object Stop : QuickReply
}

/**
 * Your server would not type a prompt into the pane. [code] is one of [SendRefusal], and [message] the
 * server's own words, shown when this build has no copy of its own for [code].
 */
data class ComposerRefusal(
    val code: String,
    val message: String,
)

/**
 * State holder for one session's view. It reads only from [repository].
 *
 * @param newClientId makes the id each prompt carries, so its delivery events can be matched to it.
 * @param nowMs your phone's clock in milliseconds since the Unix epoch, for how long a prompt has waited.
 * @param images reads and re-encodes an image you paste or pick.
 * @param bridgeHost your server's host, which links in the session may not open. Null before pairing.
 * @param listDispatcher where [state] is built. Building the chat list costs time in proportion to the conversation,
 *   so it stays off the main thread.
 */
@Suppress("TooManyFunctions") // One function per action on the screen; splitting would split its state.
class SessionViewModel(
    private val repository: SessionRepository,
    private val sessionId: String,
    private val newClientId: () -> String = { UUID.randomUUID().toString() },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val images: ImagePreparer = ImagePreparer { null },
    private val bridgeHost: String? = null,
    private val listDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private data class Local(
        val selectedThreadId: String? = null,
        val showEarlierTabs: Boolean = false,
        // Threads whose earlier conversation you opened, with the conversation start they had then.
        val expandedEarlier: Map<String, Long> = emptyMap(),
        // What those conversations held, read back from the cache, until the row folds again (ADR 0023).
        val earlierRead: Map<String, EarlierHistory> = emptyMap(),
        // The page of an open earlier conversation being read, for "Load older" or "Load newer".
        val earlierPaging: Map<String, EarlierPage> = emptyMap(),
        val draft: String = "",
        val draftVersion: Int = 0,
        val sending: Boolean = false,
        val answering: Set<String> = emptySet(),
        val feedback: Feedback? = null,
        val scrollToKey: String? = null,
        val sent: List<SentPrompt> = emptyList(),
        val refusal: ComposerRefusal? = null,
        val hooksMissing: Boolean = false,
        val hooksDismissed: Boolean = false,
        val presumedLost: Set<String> = emptySet(),
        val attachment: PreparedImage? = null,
        val preparingImage: Boolean = false,
        val previewToOpen: PreviewToOpen? = null,
        val closePrompt: ClosePreviewPrompt? = null,
        val previews: PreviewsSheetState? = null,
    )

    private val local = MutableStateFlow(Local())

    /**
     * Links you tap in Terminal and Chat. A `localhost` link opens through [openPort] at its own path, as a port
     * card does at `/`.
     */
    val links = LinkOpener(repository, sessionId, bridgeHost, viewModelScope, ::openPort, catchingUp = { catchingUp })

    // The chat list last built, so a change that leaves its inputs alone, such as typing, does not build it again.
    @Volatile private var lastChat: ChatList? = null

    // How many times this view built the chat list. For tests of how often it does.
    private val chatBuildCount = AtomicInteger()

    // The answers in flight the state last showed, kept while they are the same.
    @Volatile private var lastAnswering: Set<String> = emptySet()

    /**
     * Everything the selected thread's chat list is built from, and nothing else, so an event of another thread, a
     * turn's progress or a change of status leaves the list as it was. A data class, so an input added here takes
     * part in the comparison without more code. The timeline and the earlier read are compared by reference: the
     * reducer gives a thread a new timeline only for an event that changes it.
     *
     * @property timeline the thread's timeline in the session state.
     * @property start the thread's latest conversation start, which decides what folds.
     * @property earlier what the state kept of the thread's earlier conversations, for the row's counts.
     * @property openPorts the ports that listen, which keep their cards out of the fold.
     * @property historyStart the conversation start of the thread that owns [history], which decides if it applies.
     */
    private data class ChatInputs(
        val threadId: String?,
        val timeline: Same<List<TimelineItem>>?,
        val start: Long?,
        val earlier: EarlierFold?,
        val openPorts: List<OpenPort>,
        val expanded: Boolean,
        val history: Same<EarlierHistory>?,
        val historyStart: Long?,
        val paging: EarlierPage?,
    )

    /** [value], equal only to the very same object. */
    private class Same<T : Any>(
        val value: T,
    ) {
        override fun equals(other: Any?): Boolean = other is Same<*> && other.value === value

        override fun hashCode(): Int = System.identityHashCode(value)
    }

    /**
     * The selected thread's chat items and rows, and the [inputs] they were built from. It also remembers the row of
     * the last approval it was asked about, so a new state with the same rows does not look for it again.
     */
    private class ChatList(
        val inputs: ChatInputs,
        val items: List<TimelineItem>,
        val rows: List<TimelineRow>,
    ) {
        @Volatile private var pinned: Pair<String?, Int>? = null

        /** The index in [rows] of the card that carries approval [approvalId], or -1 when none does. */
        fun rowOf(approvalId: String?): Int {
            pinned?.takeIf { it.first == approvalId }?.let { return it.second }
            val index = approvalId?.let { id -> rows.indexOfFirst { it.carries(id) } } ?: -1
            pinned = approvalId to index
            return index
        }
    }

    /** The chat list of [selected], built again only when its inputs changed. */
    private fun chatList(
        screen: SessionScreenState,
        selected: ThreadTab?,
        local: Local,
    ): ChatList {
        val threadId = selected?.id
        val expanded = threadId != null && screen.earlierExpanded(threadId, local.expandedEarlier)
        // A subagent of an earlier conversation shows what its owner's open row read.
        val history =
            threadId?.let { local.earlierRead[it] ?: screen.earlierThreads[it]?.let(local.earlierRead::get) }
        val paging = threadId?.let(local.earlierPaging::get)
        val inputs =
            ChatInputs(
                threadId = threadId,
                timeline = threadId?.let(screen.timelines::get)?.let(::Same),
                start = threadId?.let(screen.conversationStarts::get),
                earlier = threadId?.let(screen.earlier::get),
                openPorts = screen.openPorts,
                expanded = expanded,
                history = history?.let(::Same),
                historyStart = history?.let { screen.conversationStarts[it.threadId] },
                paging = paging,
            )
        val last = lastChat
        if (last != null && last.inputs == inputs) return last
        chatBuildCount.incrementAndGet()
        val items = threadId?.let { screen.chatTimeline(it, expanded, history, paging) }.orEmpty()
        return ChatList(inputs, items, groupSteps(items, last?.rows.orEmpty())).also { lastChat = it }
    }

    /**
     * [local]'s answers in flight that are still open, as the same set as last time when that has not changed, so the
     * chat's rows see no new set on every update.
     */
    private fun answering(
        local: Local,
        screen: SessionScreenState,
    ): Set<String> {
        val open =
            if (local.answering.isEmpty()) {
                emptySet()
            } else {
                local.answering.filterTo(mutableSetOf()) { id -> screen.openApprovals.any { it.id == id } }
            }
        return lastAnswering.takeIf { it == open } ?: open.also { lastAnswering = it }
    }

    /** How many times this view built the chat list. For tests of how often it does. */
    internal val chatBuilds: Int get() = chatBuildCount.get()

    /** The newest state the earlier-window guards compare with, or null. For tests. */
    internal val newestState: SessionScreenState? get() = newest

    // The read of each thread's earlier conversation still on its way, with the conversation start it reads for, so
    // folding the row again, or a newer conversation, stops it. A read that finished takes itself out.
    private val earlierReads = ConcurrentHashMap<String, EarlierRead>()

    private class EarlierRead(
        val start: Long,
        val job: Job,
    )

    // True while the newest state is a cached chat your server has not confirmed yet (ADR 0025). Read by the actions,
    // which must not act on a chat that may be behind, so it does not wait for the screen's state to be built.
    private val catchingUp: Boolean
        get() = (load.replayCache.lastOrNull() as? SessionLoad.Ready)?.catchingUp == true

    // The newest state from the repository, which can be ahead of the screen while its list is being built. Set before
    // anything else looks at a new state, so a tap on a stale screen sees that a newer conversation started. Declared
    // before [load], which may set it while the view model is being built.
    @Volatile private var newest: SessionScreenState? = null

    /**
     * The session as the repository shows it, followed for as long as this view model lives, so leaving the screen for
     * Files, a preview or the background never starts it over. The repository closes its socket in the background and
     * catches up in one state on return. A shared flow, not a state flow: comparing two states would walk the chat.
     */
    private val load: SharedFlow<SessionLoad> =
        repository
            .openSession(sessionId)
            .onEach { load ->
                when (load) {
                    is SessionLoad.Ready -> {
                        newest = load.state
                        dropStaleEarlier(load.state)
                    }

                    // Another server, or none: the guards must not compare with the chat of the one before.
                    is SessionLoad.Loading -> {
                        newest = null
                    }
                }
            }
            // Off the main thread, where the list is built, so a busy main thread never holds the newest state back.
            .shareIn(viewModelScope + listDispatcher, SharingStarted.Eagerly, replay = 1)

    val state: StateFlow<SessionUiState> =
        combine(
            // Conflated, so updates that queued while a list was being built are built once, as the latest.
            load.conflate(),
            local,
            repository.connection,
        ) { load, local, connection ->
            val ready = (load as? SessionLoad.Ready)?.state
            val screen = ready ?: SessionScreenState(sessionId, session = (load as? SessionLoad.Loading)?.session)
            val selected =
                screen.threads.firstOrNull { it.id == local.selectedThreadId }
                    ?: screen.mainThread
                    ?: screen.threads.firstOrNull()
            val tabRow =
                threadTabRow(
                    screen.threads,
                    screen.threadActivityMs,
                    selected?.id,
                    screen.serverNowMs,
                    local.showEarlierTabs,
                    screen.hiddenThreads(local.expandedEarlier),
                )
            val chat = chatList(screen, selected, local)
            val pinned = screen.openApprovals.lastOrNull()
            SessionUiState(
                screen = screen,
                isLoaded = ready != null,
                showProgress = ready == null && (load as? SessionLoad.Loading)?.showProgress == true,
                catchingUp = (load as? SessionLoad.Ready)?.catchingUp == true,
                selectedThread = selected,
                tabs = tabRow.shown,
                earlierTabs = tabRow.earlier,
                timeline = chat.items,
                rows = chat.rows,
                pinned = pinned,
                pinnedRow = chat.rowOf(pinned?.id),
                draft = local.draft,
                draftVersion = local.draftVersion,
                sending = local.sending,
                answering = answering(local, screen),
                feedback = local.feedback,
                connection = connection,
                scrollToKey = local.scrollToKey,
                echoes = promptEchoes(local.sent, screen.deliveries, screen::hasUserMessage, local.presumedLost),
                refusal = local.refusal,
                offerHooks = local.hooksMissing && !local.hooksDismissed,
                attachment = local.attachment,
                preparingImage = local.preparingImage,
                previewToOpen = local.previewToOpen,
                closePrompt = local.closePrompt,
                previews = local.previews,
            )
        }
            // Built off the main thread. The state flow keeps only the latest, and the conflated session updates above
            // keep a burst of streamed tokens from queueing builds.
            .flowOn(listDispatcher)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                SessionUiState(screen = SessionScreenState(sessionId)),
            )

    init {
        viewModelScope.launch { markQueuedOnReconnect() }
    }

    /**
     * Each time the event socket comes back after being down, prompts still queued, or sent over
     * [SENT_TOO_LONG_MS] ago with no word since, may be gone: your server keeps its queue in memory only.
     * They show as not delivered until a later state for them arrives.
     */
    private suspend fun markQueuedOnReconnect() {
        var wasLive = false
        var dropped = false
        repository.connection.collect { connection ->
            val live = connection == ConnectionState.Live
            if (live && wasLive && dropped) {
                val sentAt = local.value.sent.associate { it.clientId to it.sentAtMs }
                val now = nowMs()
                val waiting =
                    promptEchoes(local.value.sent, state.value.screen.deliveries)
                        .filter { echo ->
                            echo.state == EchoState.QUEUED ||
                                (echo.state == EchoState.SENT && now - (sentAt[echo.clientId] ?: 0) > SENT_TOO_LONG_MS)
                        }.mapTo(mutableSetOf()) { it.clientId }
                local.update { it.copy(presumedLost = it.presumedLost + waiting) }
            }
            if (live) {
                wasLive = true
                dropped = false
            } else if (wasLive) {
                dropped = true
            }
        }
    }

    fun selectThread(threadId: String) {
        local.update { it.copy(selectedThreadId = threadId) }
    }

    /** You tapped the "earlier" tab: every thread shows until you leave the session. */
    fun showEarlierTabs() {
        local.update { it.copy(showEarlierTabs = true) }
    }

    /**
     * You tapped a thread's "earlier conversation" row: it opens, with that conversation's subagent tabs, or folds
     * again. A conversation that starts later folds it once more.
     */
    fun toggleEarlierConversation(threadId: String) {
        val screen = state.value.screen
        local.update {
            it.copy(
                expandedEarlier = screen.toggleEarlier(threadId, it.expandedEarlier),
                earlierRead = it.earlierRead - threadId,
                earlierPaging = it.earlierPaging - threadId,
            )
        }
        earlierReads.remove(threadId)?.job?.cancel()
        val start = screen.conversationStarts[threadId]
        if (start == null || !screen.earlierExpanded(threadId, local.value.expandedEarlier)) return
        // The fold keeps only the current conversation, so the earlier ones are read back from the cache.
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val history = repository.earlierConversation(screen, threadId)
                local.update { now ->
                    if (now.expandedEarlier[threadId] == history.start) {
                        now.copy(earlierRead = now.earlierRead + (threadId to history))
                    } else {
                        now
                    }
                }
            }
        val read = EarlierRead(start, job)
        earlierReads[threadId] = read
        // The screen this was tapped on can be behind the newest state, which the list is still being built for. A
        // newer conversation that already started would never stop this read, so it does not start.
        if (newest?.conversationStarts?.get(threadId) != start) {
            earlierReads.remove(threadId, read)
            job.cancel()
            return
        }
        job.invokeOnCompletion { earlierReads.remove(threadId, read) }
        job.start()
    }

    /**
     * You tapped "Load older" or "Load newer" in a thread's open earlier conversation: its window moves by a page
     * (ADR 0023). The window lets go of its far end first, and the row shows that smaller window while the page is
     * read, so the window it let go of is not held beside the page. A tap while a read for the thread is on its way,
     * or with nothing to read that way, does nothing. A tap on a window a newer conversation already made stale
     * reads nothing. A read that comes back after the row folded, a newer conversation started or the window changed
     * is dropped.
     */
    fun loadEarlierPage(
        threadId: String,
        page: EarlierPage,
    ) {
        val window =
            local.value.earlierRead[threadId]
                ?.takeIf { if (page == EarlierPage.OLDER) it.hasOlder else it.hasNewer }
                ?.takeUnless { earlierReads.containsKey(threadId) }
                ?: return
        val screen = state.value.screen
        local.update { it.copy(earlierPaging = it.earlierPaging + (threadId to page)) }
        // Handed to the job and taken out of this holder there, so nothing keeps the window it lets go of alive
        // while the page is read.
        val source = AtomicReference(window)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val kept = makeRoom(threadId, page, source) ?: return@launch
                // The item just above "Load newer", or just below "Load older". Once the page lands beside it, the
                // list brings it into view, so you read on from where you were. Without it the list holds the row
                // with the button in place, and older items push the one you read far below the screen.
                val items = kept.timelines[threadId]
                val anchor = if (page == EarlierPage.NEWER) items?.lastOrNull()?.key else items?.firstOrNull()?.key
                val moved = repository.earlierPage(screen, kept, page)
                local.update { now ->
                    // By identity: the window it moved must still be the one the row shows.
                    if (now.earlierRead[threadId] === kept) {
                        now.copy(
                            earlierRead = now.earlierRead + (threadId to moved),
                            earlierPaging = now.earlierPaging - threadId,
                            scrollToKey = anchor?.takeIf { moved.failed == null } ?: now.scrollToKey,
                        )
                    } else {
                        now
                    }
                }
            }
        // Only a tap on the main thread starts a read, so none started since the check above.
        val read = EarlierRead(window.start, job)
        earlierReads[threadId] = read
        // The newest state can be ahead of the screen this was tapped on, with a newer conversation whose list is
        // still being built. Its window is stale: no page is read for it, and it goes.
        if (newest?.conversationStarts?.get(threadId) != window.start) {
            earlierReads.remove(threadId, read)
            job.cancel()
            local.update { now ->
                now.copy(
                    earlierRead =
                        if (now.earlierRead[threadId] ===
                            window
                        ) {
                            now.earlierRead - threadId
                        } else {
                            now.earlierRead
                        },
                    earlierPaging = now.earlierPaging - threadId,
                )
            }
            return
        }
        job.invokeOnCompletion { earlierReads.remove(threadId, read) }
        job.start()
    }

    /**
     * The window in [source] with room made for [page], off the main thread, and shown in its place, so the row
     * shows the smaller window while the page is read. A failed read is cleared, so the spinner and "Couldn't read"
     * never show together. Null when the row no longer shows that window.
     */
    private suspend fun makeRoom(
        threadId: String,
        page: EarlierPage,
        source: AtomicReference<EarlierHistory>,
    ): EarlierHistory? {
        val window = source.getAndSet(null) ?: return null
        val kept = repository.earlierRoom(window, page).let { if (it.failed == null) it else it.copy(failed = null) }
        var shown = false
        local.update { now ->
            shown = now.earlierRead[threadId] === window
            if (shown) now.copy(earlierRead = now.earlierRead + (threadId to kept)) else now
        }
        return kept.takeIf { shown }
    }

    /** What the earlier conversations this view holds come to, by the estimate of ADR 0022. For tests of memory. */
    internal val earlierHeldBytes: Long get() =
        local.value.earlierRead.values
            .sumOf { it.heldBytes() }

    /** How many threads' earlier conversations this view holds in memory now. For tests of letting them go. */
    internal val earlierHeld: Int get() = local.value.earlierRead.size

    /**
     * Lets go of what was read for an earlier conversation once a newer one started on its thread, and stops a read
     * still on its way for it: its row is folded again, and the read could hold up to the budget of ADR 0023.
     */
    private fun dropStaleEarlier(screen: SessionScreenState) {
        for ((threadId, read) in earlierReads) {
            if (screen.conversationStarts[threadId] != read.start &&
                earlierReads.remove(threadId, read)
            ) {
                read.job.cancel()
            }
        }
        if (local.value.earlierRead.any { (threadId, history) ->
                screen.conversationStarts[threadId] != history.start
            }
        ) {
            local.update { now ->
                val kept =
                    now.earlierRead.filter { (threadId, history) ->
                        screen.conversationStarts[threadId] ==
                            history.start
                    }
                now.copy(earlierRead = kept, earlierPaging = now.earlierPaging.filterKeys { it in kept })
            }
        }
    }

    fun updateDraft(text: String) {
        local.update { it.copy(draft = text, refusal = if (text.isEmpty()) it.refusal else null) }
    }

    /**
     * Asks your server whether this session's project has the reader's hooks, so Chat can offer to set
     * them up. Only a session in tmux has them. Called when the screen shows, so a setup you just finished
     * hides the offer.
     */
    fun checkHooks() {
        viewModelScope.launch {
            // The cached session may still be loading when the screen first shows.
            if (!state.first { it.screen.session != null }.inTmux) return@launch
            val result = repository.hookSetup(sessionId)
            if (result is CommandResult.Ok) local.update { it.copy(hooksMissing = !result.value.installed) }
        }
    }

    /** You chose "Not now" on the hook setup offer. It stays hidden until the screen is opened again. */
    fun dismissHooksOffer() {
        local.update { it.copy(hooksDismissed = true) }
    }

    /** Adds dictated text to the end of the draft. */
    fun appendDictation(text: String) {
        val spoken = text.trim()
        if (spoken.isEmpty()) return
        local.update {
            it.copy(
                draft = if (it.draft.isBlank()) spoken else "${it.draft.trimEnd()} $spoken",
                draftVersion = it.draftVersion + 1,
            )
        }
    }

    /**
     * Sends the draft and the attached image. Both are cleared only once the bridge takes the prompt. Your message
     * then arrives back as an event. For a session in tmux the text goes exactly as typed, leading `!` and `/`
     * included, and it shows as sent or queued until the agent has it.
     */
    fun send() {
        val draft = local.value.draft
        val image = local.value.attachment
        if (draft.isBlank() && image == null) return
        // Read once: a newer state can land from the list thread at any moment.
        val inTmux = state.value.inTmux
        prompt(if (inTmux) draft else draft.trim(), clearDraft = true, image = image, inTmux = inTmux)
    }

    /**
     * Reads the image at [uri], from the photo picker or pasted into the composer, and attaches it in place of any
     * image attached before. One that cannot be read leaves a note and changes nothing.
     */
    fun attachImage(uri: String) {
        local.update { it.copy(preparingImage = true) }
        viewModelScope.launch {
            val prepared = images.prepare(uri)
            local.update {
                it.copy(
                    preparingImage = false,
                    attachment = prepared ?: it.attachment,
                    feedback = if (prepared == null) Feedback.ImageUnreadable else it.feedback,
                )
            }
        }
    }

    /** Takes the attached image off the next prompt. */
    fun removeImage() {
        local.update { it.copy(attachment = null) }
    }

    fun quickReply(reply: QuickReply) {
        when (reply) {
            is QuickReply.Prompt -> {
                prompt(reply.text, clearDraft = false)
            }

            QuickReply.Stop -> {
                state.value.screen.mainThread
                    ?.let { cancel(it.id) }
            }
        }
    }

    /** Switches the session's permission mode. The header shows the new mode when its `session_updated` arrives. */
    fun setMode(modeId: String) {
        viewModelScope.launch {
            local.update { it.copy(feedback = repository.setMode(sessionId, modeId).feedback()) }
        }
    }

    fun cancel(threadId: String) {
        viewModelScope.launch {
            local.update { it.copy(feedback = repository.cancel(sessionId, threadId).feedback()) }
        }
    }

    /**
     * Answers an approval. Its buttons stay disabled until the repository drops it. They come back
     * only when the answer can be tried again: an approval that the bridge says is already answered
     * or unknown stays disabled until its `approval_resolved` event clears it.
     */
    fun approve(
        approvalId: String,
        optionId: String,
    ) = answer(approvalId, optionId, null)

    /** Sends every answer to an approval's set of questions at once. It is held like any other answer. */
    fun answerQuestions(
        approvalId: String,
        answers: Map<String, String>,
    ) = answer(approvalId, QUESTION_ANSWERS_OPTION, answers)

    private fun answer(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>?,
    ) {
        if (approvalId in local.value.answering || catchingUp) return
        local.update { it.copy(answering = it.answering + approvalId) }
        viewModelScope.launch {
            val result = repository.approve(approvalId, optionId, answers)
            local.update {
                it.copy(
                    answering = if (result.canRetryAnswer()) it.answering - approvalId else it.answering,
                    feedback = result.feedback(),
                )
            }
        }
    }

    /** Opens the approval's thread and asks the list to scroll to its tool card. */
    fun jumpTo(approval: ApprovalCard) {
        local.update {
            it.copy(
                selectedThreadId = approval.threadId ?: it.selectedThreadId,
                scrollToKey = approval.toolCallId,
            )
        }
    }

    fun scrolledToKey() {
        local.update { it.copy(scrollToKey = null) }
    }

    fun dismissFeedback() {
        local.update { it.copy(feedback = null) }
    }

    // True while a claim or a close is on its way to your server. Taps meanwhile are dropped, so a double tap
    // claims once and opens the browser once. Read and written on the main thread only.
    private var claiming = false

    // The wait for an opened preview to reach the session. A new open cancels it, so an earlier preview never
    // opens over what you tapped since. viewModelScope cancels it when the view model is cleared.
    private var waiting: Job? = null

    /**
     * Opens a preview of [port] in the preview browser, at [path] (see
     * [ai.tatawur.rafiq.client.web.previewPath]). A port whose preview is still open opens that one, with no new
     * claim on a slot. Otherwise, including when that preview has ended, your server is asked for one. When every
     * slot is in use, the screen asks whether to close the preview used least recently, and nothing closes until
     * you say yes. A tap while an earlier one is on its way to your server does nothing.
     *
     * The Previews sheet closes first, so what follows, a busy-slot question or a note that nothing opened, shows
     * on the session and not behind the sheet.
     */
    fun openPort(
        port: Int,
        path: String = ROOT_PATH,
    ) {
        if (claiming || catchingUp) return
        local.update { it.copy(previews = null) }
        waiting?.cancel()
        val screen = state.value.screen
        val previewId =
            screen.openPorts
                .firstOrNull { it.port == port }
                ?.previewId
                ?.takeIf { screen.hasOpenPreview(it) }
        if (previewId != null) {
            local.update { it.copy(previewToOpen = PreviewToOpen(previewId, path)) }
        } else {
            whileClaiming { claim(port, path, afterClosing = false) }
        }
    }

    /** Shows the Previews sheet, with an empty address field. */
    fun showPreviews() {
        local.update { it.copy(previews = PreviewsSheetState()) }
    }

    /** Closes the Previews sheet. Nothing opens. */
    fun hidePreviews() {
        local.update { it.copy(previews = null) }
    }

    /** You typed in the sheet's address field. What the last Go said no longer applies. */
    fun editAddress(address: String) {
        local.update { it.copy(previews = it.previews?.copy(address = address, problem = null)) }
    }

    /**
     * Go on the sheet's address field, read by [parsePreviewAddress]. A port of this session opens at its path as
     * Open does. A public page or a sign-in opens as the same link tapped in the session would, through [links].
     * A port the session does not listen on, or an address that is refused, opens nothing and says why under the
     * field. Your server is not asked about a port the session does not list.
     */
    fun goToAddress() {
        val sheet = local.value.previews ?: return
        // The Go button is off while catching up. A port goes to your server, and so may a link's sign-in.
        if (sheet.address.isBlank() || catchingUp) return
        when (val address = parsePreviewAddress(sheet.address, bridgeHost)) {
            is PreviewAddress.Port -> {
                val listening =
                    state.value.screen.openPorts
                        .map { it.port }
                if (address.port in listening) {
                    openPort(address.port, address.path)
                } else {
                    showProblem(AddressProblem.NotListening(address.port))
                }
            }

            is PreviewAddress.Link -> {
                hidePreviews()
                links.onTap(address.url)
            }

            is PreviewAddress.Refused -> {
                showProblem(AddressProblem.Refused(address.reason))
            }
        }
    }

    private fun showProblem(problem: AddressProblem) {
        local.update { it.copy(previews = it.previews?.copy(problem = problem)) }
    }

    /** You said yes on [SessionUiState.closePrompt]: its preview closes, then the port is asked for once more. */
    fun closeAndOpen() {
        val prompt = local.value.closePrompt
        if (prompt == null || claiming || catchingUp) return
        local.update { it.copy(closePrompt = null) }
        waiting?.cancel()
        whileClaiming {
            val closed = repository.closePreview(prompt.preview.id)
            // Unknown to your server means it ended already, so its slot is free all the same.
            if (closed is CommandResult.Ok || closed == CommandResult.NotFound) {
                claim(prompt.port, prompt.path, afterClosing = true)
            } else {
                local.update { it.copy(feedback = closed.feedback()) }
            }
        }
    }

    /** You said no on [SessionUiState.closePrompt]. Nothing closes and nothing opens. */
    fun keepPreviews() {
        local.update { it.copy(closePrompt = null) }
    }

    /** Runs [work], a claim or a close then a claim, with further taps dropped until it is done. */
    private fun whileClaiming(work: suspend () -> Unit) {
        claiming = true
        viewModelScope.launch {
            try {
                work()
            } finally {
                claiming = false
            }
        }
    }

    /**
     * Asks your server for a preview of [port]. Busy slots prompt to close one, but only the first time: after a
     * close you agreed to, busy again just says so, so the screen never asks twice in a row.
     */
    private suspend fun claim(
        port: Int,
        path: String,
        afterClosing: Boolean,
    ) {
        val result = repository.openPort(sessionId, port)
        when (val answer = (result as? CommandResult.Ok)?.value) {
            is PortOpen.Opened -> {
                waiting = viewModelScope.launch { showWhenReady(PreviewToOpen(answer.preview.id, path)) }
            }

            is PortOpen.SlotsBusy -> {
                val oldest = leastRecentlyUsed(answer.previews)
                local.update {
                    if (afterClosing || oldest == null) {
                        it.copy(feedback = SlotsBusyFeedback)
                    } else {
                        it.copy(closePrompt = ClosePreviewPrompt(port, oldest, path))
                    }
                }
            }

            null -> {
                local.update { it.copy(feedback = result.portFeedback()) }
            }
        }
    }

    /**
     * Has the screen open [preview] once its card is in the session, since the preview browser reads the
     * preview's address from there. The wait is bounded: a preview whose event never comes says so instead of
     * opening by surprise later.
     */
    private suspend fun showWhenReady(preview: PreviewToOpen) {
        val ready =
            withTimeoutOrNull(PREVIEW_WAIT) {
                repository.session(sessionId).first { it.hasOpenPreview(preview.previewId) }
            }
        local.update {
            if (ready == null) it.copy(feedback = PreviewNotOpenedFeedback) else it.copy(previewToOpen = preview)
        }
    }

    /** The screen opened [SessionUiState.previewToOpen]. */
    fun previewOpened() {
        local.update { it.copy(previewToOpen = null) }
    }

    fun dismissRefusal() {
        local.update { it.copy(refusal = null) }
    }

    /** Read-only scrollback of the pane in tmux window [window], for the Terminal overlay. */
    suspend fun terminalHistory(window: Int?): CommandResult<TerminalHistory> =
        repository.terminalHistory(sessionId, window, Scrollback.HISTORY_LINES)

    /**
     * Sends [text], with [image] uploaded first when there is one. Nothing is sent when the upload fails. [inTmux] is
     * the state the caller read, so one prompt never sees two different states.
     */
    private fun prompt(
        text: String,
        clearDraft: Boolean,
        image: PreparedImage? = null,
        inTmux: Boolean = state.value.inTmux,
    ) {
        if (local.value.sending) return
        val clientId = newClientId()
        local.update { it.copy(sending = true, refusal = null) }
        viewModelScope.launch {
            val imageIds = uploaded(image) ?: return@launch
            val result = repository.prompt(sessionId, text, clientId, imageIds)
            val refusal = result.refusal()
            local.update {
                val accepted = result is CommandResult.Ok
                val echo = SentPrompt(clientId, text, nowMs(), imageIds.size)
                (if (accepted) it.sent(clearDraft, image) else it).copy(
                    sending = false,
                    feedback = if (refusal == null) result.feedback() else null,
                    refusal = refusal,
                    sent = if (accepted && inTmux) it.stillPending() + echo else it.sent,
                    hooksMissing = it.hooksMissing || refusal?.code == SendRefusal.HOOKS_NOT_INSTALLED,
                    hooksDismissed = it.hooksDismissed && refusal?.code != SendRefusal.HOOKS_NOT_INSTALLED,
                )
            }
        }
    }

    /**
     * The id of [image] once uploaded, none without an image, or null when the upload failed. A failure ends the
     * send and says why.
     */
    private suspend fun uploaded(image: PreparedImage?): List<String>? {
        if (image == null) return emptyList()
        val upload = repository.uploadImage(sessionId, image.bytes, image.mimeType)
        if (upload !is CommandResult.Ok) local.update { it.copy(sending = false, feedback = upload.feedback()) }
        return (upload as? CommandResult.Ok)?.value?.imageId?.let(::listOf)
    }

    /** What the bridge took leaves the composer: the draft when [clearDraft], and [image] unless replaced since. */
    private fun Local.sent(
        clearDraft: Boolean,
        image: PreparedImage?,
    ): Local =
        copy(
            draft = if (clearDraft) "" else draft,
            draftVersion = if (clearDraft) draftVersion + 1 else draftVersion,
            attachment = attachment.takeUnless { image != null && it === image },
        )

    /** The sent prompts the agent does not have yet. Delivered ones are dropped so the list stays short. */
    private fun Local.stillPending(): List<SentPrompt> {
        val screen = state.value.screen
        val waiting =
            promptEchoes(
                sent,
                screen.deliveries,
                screen::hasUserMessage,
            ).mapTo(mutableSetOf()) { it.clientId }
        return sent.filter { it.clientId in waiting }
    }

    private companion object {
        /**
         * Why a port did not open. Only NotFound means the port went away. A gone session, which the bridge answers
         * with a 404 of its own, reads as the session it is. Anything else, an old bridge's bare 404 included,
         * keeps the usual feedback.
         */
        fun CommandResult<*>.portFeedback(): Feedback? =
            when {
                this == CommandResult.NotFound -> PortGoneFeedback
                this is CommandResult.Failed && code == FileErrorCodes.SESSION_NOT_FOUND -> Feedback.NotFound
                else -> feedback()
            }

        /** Whether the preview's card is in the session and can still be opened. */
        fun SessionScreenState.hasOpenPreview(previewId: String): Boolean =
            timelines.values.any { items ->
                items.any { it is TimelineItem.Notice && it.key == "preview:$previewId" && it.url != null }
            }

        // A prompt your server took but said nothing more about for this long is likely lost at a reconnect.
        // Typing it at once takes about a second, and "not confirmed" comes after about five.
        const val SENT_TOO_LONG_MS = 10_000L

        // How long an opened port's preview may take to reach the session. Its event follows the answer at
        // once over a live socket, so this only runs out when the socket is down.
        val PREVIEW_WAIT = 15.seconds

        // Keeps the chat list built across a configuration change such as unfolding.
        const val STOP_TIMEOUT_MS = 5_000L

        val REFUSAL_CODES =
            setOf(
                SendRefusal.AGENT_WAITING,
                SendRefusal.INPUT_NOT_EMPTY,
                SendRefusal.AGENT_NOT_RUNNING,
                SendRefusal.STATE_UNKNOWN,
                SendRefusal.HOOKS_NOT_INSTALLED,
                SendRefusal.NOT_CONFIRMED,
                SendRefusal.QUEUE_FULL,
            )

        /** The send guard's refusal, when that is why the prompt was not taken. */
        fun CommandResult<*>.refusal(): ComposerRefusal? =
            (this as? CommandResult.Failed)?.takeIf { it.code in REFUSAL_CODES }?.let {
                ComposerRefusal(
                    it.code,
                    it.message,
                )
            }
    }
}
