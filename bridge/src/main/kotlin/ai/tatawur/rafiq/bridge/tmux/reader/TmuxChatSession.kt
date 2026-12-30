package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.auth.AuthFlows
import ai.tatawur.rafiq.bridge.auth.DeviceCodeDetector
import ai.tatawur.rafiq.bridge.auth.DeviceCodeWatch
import ai.tatawur.rafiq.bridge.hook.HookEnvelope
import ai.tatawur.rafiq.bridge.hook.HookReply
import ai.tatawur.rafiq.bridge.hook.HookSettings
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.bridge.sessions.TMUX_SESSION_PREFIX
import ai.tatawur.rafiq.bridge.uploads.ResolvedImage
import ai.tatawur.rafiq.bridge.uploads.userContent
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.SendRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The waits of the reader and the send guard, in one place so tests can name them. */
data class ReaderTiming(
    /** How long a step's card waits for the text written before it. */
    val orderWindow: Duration = 250.milliseconds,
    /** How long after a `Stop` the reply is checked, so late batches and the record can catch up. */
    val stopWait: Duration = 1.seconds,
    /** How often the agent's status is read while a turn runs or a prompt waits. */
    val poll: Duration = 1500.milliseconds,
    /**
     * How old a status list may be and still serve another session's poll. Under [poll], so each session still
     * sees a new list on every poll of its own.
     */
    val sharedStatuses: Duration = 1.seconds,
    /** How long without a hook before the status alone may end or start a turn. */
    val quiet: Duration = 2.seconds,
    /** How long the bridge waits for a sign that a typed prompt landed. */
    val confirmWait: Duration = 5.seconds,
    /** How often the input box is read while confirming a prompt that starts no turn. */
    val boxPoll: Duration = 300.milliseconds,
    /**
     * How long a phone may take to answer an approval or a question: a day, less a minute, so it ends before the
     * installed hook's own timeout of a day. Your desk can answer at any time.
     */
    val phoneDeadline: Duration = HookSettings.PERMISSION_TIMEOUT_SECONDS.seconds - 1.minutes,
    /** How long a prompt may wait for a busy agent before it is given up as not delivered. */
    val queueMaxAge: Duration = 10.minutes,
)

/** What every session's Chat shares: the reader's collaborators and its waits. */
@Suppress("LongParameterList") // A bundle of collaborators, so each session takes one parameter instead of ten.
internal class ReaderContext(
    val log: ReaderLog,
    val guard: SendGuard,
    val statuses: AgentStatusSource,
    val approvals: PhoneApprovals,
    val offsets: ReaderOffsets,
    val hooksInstalled: suspend (projectPath: String) -> Boolean,
    val scope: CoroutineScope,
    val nowMs: () -> Long,
    val ioDispatcher: CoroutineDispatcher,
    val timing: ReaderTiming,
    /** Claude Code's folder of session records. A record path outside it is never read. Null reads none. */
    val recordRoot: Path?,
    /** Where a queued prompt registers with its device, so revoking the device drops it. */
    val registry: ConnectionRegistry?,
    /** Adds the session fields the log does not store, such as `terminalAllowed`, to a `SessionUpdated`. */
    val present: (Session) -> Session = { it },
    /** Your home folder, under which a Claude Code config folder of its own may keep records. Null allows none. */
    val homeDir: Path? = null,
    /** Where a pane is read while a shell command runs in it, for a device-code sign-in. Null reads none. */
    val panes: PaneIo? = null,
    /** The Terminal gate's allow-list, by tmux session name. A pane is read only while its session is on it. */
    val allows: (tmuxSessionName: String) -> Boolean = { false },
    /** The bridge's sign-ins. A device-code card is opened through them, and tmux sessions get no redirect relay. */
    val signIns: AuthFlows = AuthFlows(),
)

/** A Claude pane the tmux scan found, with what `claude agents --json` said about its process. */
data class FoundPane(
    val paneId: String,
    val agentPid: Long,
    val isCurrent: Boolean,
    val claudeSessionId: String?,
    val recordPath: Path?,
    /** Every `claude` process under the pane. The hook's own pid wins when it is one of them. */
    val candidates: List<Long> = listOf(agentPid),
)

/**
 * One tmux session's Chat: every Claude pane in it, the approvals they raise and the prompts you send.
 *
 * Hook events, timers and status reads go through one inbox and are handled one at a time, in order, by one
 * coroutine. That keeps a turn's events in the order the agent produced them. Prompts are typed by the caller's
 * coroutine under [sendLock], so a slow confirmation never holds up the events that confirm it.
 *
 * The first Claude pane found is the main thread, and prompts go to it. Every other Claude pane in the session
 * is followed too, on a thread of its own.
 */
@Suppress("TooManyFunctions", "LargeClass") // The reader's event loop: one handler per input, kept together.
internal class TmuxChatSession(
    val sessionId: String,
    context: ReaderContext,
) {
    // The threads known to have chat, from this run or the log, so a new conversation knows whether it has one to
    // fold, and the threads the log was already asked about.
    private val threadsWithChat = HashSet<String>()
    private val threadsAskedOfLog = HashSet<String>()

    // Every event the reader writes goes through here, which notes the threads that have chat.
    private val log: ReaderLog =
        object : ReaderLog by context.log {
            override suspend fun append(
                sessionId: String,
                payload: EventPayload,
            ) {
                chatThreadOf(payload)?.let(threadsWithChat::add)
                context.log.append(sessionId, payload)
            }
        }
    private val present = context.present
    private val guard = context.guard
    private val statuses = context.statuses
    private val approvals = context.approvals
    private val offsets = context.offsets
    private val hooksInstalled = context.hooksInstalled
    private val scope = context.scope
    private val nowMs = context.nowMs
    private val ioDispatcher = context.ioDispatcher
    private val timing = context.timing
    private val recordRoot = context.recordRoot
    private val homeDir = context.homeDir
    private val warnedOutside = AtomicBoolean(false)
    private val registry = context.registry
    private val paneIo = context.panes
    private val allows = context.allows

    /** The session's device-code card, tied to the shell command whose output showed it. See [watchScreens]. */
    private val signIns = DeviceCodeWatch(sessionId, context.signIns)

    private sealed interface Input {
        class Hook(
            val envelope: HookEnvelope,
        ) : Input

        class Permission(
            val envelope: HookEnvelope,
            val raised: CompletableDeferred<PendingPhoneApproval?>,
        ) : Input

        class FlushCard(
            val paneId: String,
            val toolUseId: String,
        ) : Input

        class StopDue(
            val paneId: String,
            val generation: Int,
        ) : Input

        class Statuses(
            val statuses: Map<Long, AgentStatus>?,
            val screens: List<CommandScreen> = emptyList(),
            /** What the screen of each pane read for its turn showed, by pane id. The text itself is dropped. */
            val turns: Map<String, ScreenTurn> = emptyMap(),
        ) : Input

        class Found(
            val panes: List<FoundPane>,
        ) : Input

        class Refresh(
            val paneId: String?,
        ) : Input

        data object Tick : Input

        /** The tmux source reset the session's status. See [onRecreated]. */
        data object Rewrite : Input

        data object DrainDone : Input

        /** The first input: settles what an earlier run of the bridge left open. */
        data object Restore : Input
    }

    /** What a pane showed while the shell command [toolUseId] ran in it. */
    private class CommandScreen(
        val paneId: String,
        val toolUseId: String,
        val text: String,
    )

    /**
     * A prompt the bridge typed and is waiting to see land. [text] is what you wrote, without the images, so it
     * still matches the prompt the agent reports once each image's path became an `[Image #N]` mark.
     */
    private class ExpectedPrompt(
        val paneId: String,
        val text: String,
        val clientId: String,
        val images: List<ResolvedImage> = emptyList(),
    ) {
        val confirmed = CompletableDeferred<Unit>()

        /** Set by whoever writes the prompt's message, so it is written once. */
        val logged = AtomicBoolean(false)

        /** True once it was marked not delivered, so a late landing can still deliver it. */
        @Volatile var failed = false

        @Volatile var finishedAtMs = 0L
    }

    private class QueuedPrompt(
        val text: String,
        val clientId: String,
        val queuedAtMs: Long,
        val images: List<ResolvedImage>,
    ) {
        /** Its registration with the device that sent it, closed when it leaves the queue. */
        @Volatile var registration: AutoCloseable? = null
    }

    private val inbox = Channel<Input>(Channel.UNLIMITED)
    private val panes = LinkedHashMap<String, PaneConversation>()

    /** The subagent threads an earlier run of the bridge wrote, by thread id. See [restore]. */
    private val storedSubagents = HashMap<String, AgentThread>()
    private val sendLock = Mutex()
    private val expected = AtomicReference<ExpectedPrompt?>(null)
    private val queue = ConcurrentLinkedQueue<QueuedPrompt>()

    /**
     * Prompts whose wait just ended, newest last: one marked not delivered may still land, and one confirmed by
     * the box clearing may still send its hook. Either way its message is written once.
     */
    private val recent = ConcurrentLinkedDeque<ExpectedPrompt>()
    private var polling = false
    private var tickScheduled = false
    private var draining = false
    private var nextWorker = 1

    @Volatile private var mainTarget: PaneTarget? = null

    /** The main pane, so the send guard can see whether the hooks have a turn open in it. */
    @Volatile private var mainPane: PaneConversation? = null

    /** The main pane's permission mode, as its hooks last reported it. */
    @Volatile var permissionMode: String? = null
        private set

    private val loop =
        scope.launch {
            for (input in inbox) {
                @Suppress("TooGenericExceptionCaught") // One bad event must not stop the session's Chat.
                try {
                    handle(input)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.warn("The reader skipped an input for {}: {}", sessionId, failure.toString())
                }
            }
        }

    init {
        inbox.trySend(Input.Restore)
    }

    /** An observer event from one of this session's panes. Returns at once. */
    fun onEvent(envelope: HookEnvelope) {
        inbox.trySend(Input.Hook(envelope))
    }

    /** What the tmux scan found in this session: every pane that runs Claude now. */
    fun onFound(found: List<FoundPane>) {
        inbox.trySend(Input.Found(found))
    }

    /**
     * Holds a permission request until a phone answers it, the desk does, the deadline passes or the hook goes
     * away. Null means "ask at the desk".
     */
    suspend fun onPermission(envelope: HookEnvelope): HookReply? {
        val raised = CompletableDeferred<PendingPhoneApproval?>()
        inbox.send(Input.Permission(envelope, raised))
        val approval =
            try {
                raised.await()
            } catch (cancelled: CancellationException) {
                // The hook left before the request was raised. The loop sees the cancel and settles it.
                raised.cancel()
                throw cancelled
            } ?: return null
        try {
            withTimeoutOrNull(timing.phoneDeadline) { approval.reply.await() }
            if (!approval.reply.isCompleted) approvals.settleRequest(approval.reply, ApprovalOutcome.ASK_AT_DESK)
            // Whoever settled it completes the reply right after, so wait for it rather than read it.
            return approval.reply.await()
        } catch (cancelled: CancellationException) {
            // The hook disconnected: release the approval at once.
            withContext(NonCancellable) { approvals.settleRequest(approval.reply, ApprovalOutcome.ASK_AT_DESK) }
            throw cancelled
        }
    }

    /**
     * The tmux session was started again and its status reset to done. It comes after the scan's [onFound], so a
     * pane of the old session no longer has an agent, and only the panes that run Claude now write again.
     */
    fun onRecreated() {
        inbox.trySend(Input.Rewrite)
    }

    /** An approval settled, so the pane's status and progress may change. */
    fun onApprovalSettled(paneId: String) {
        inbox.trySend(Input.Refresh(paneId))
    }

    /**
     * Your prompt from a phone, through the send guard. See [TmuxChat.prompt].
     */
    suspend fun prompt(
        text: String,
        clientId: String?,
        deviceId: String? = null,
        images: List<ResolvedImage> = emptyList(),
    ) {
        val clean = sanitizePrompt(text)
        if (clean.isBlank() && images.isEmpty()) {
            throw SessionException.Invalid("empty_prompt", "The prompt text is empty.")
        }
        val refusal = sendLock.withLock { send(clean, clientId ?: ("c-" + UUID.randomUUID()), deviceId, images) }
        if (refusal != null) throw SessionException.Conflict(refusal.code, refusal.message)
    }

    /** The guard, then typing or queueing. Returns why the prompt was refused, or null when it was taken. */
    private suspend fun send(
        text: String,
        clientId: String,
        deviceId: String?,
        images: List<ResolvedImage>,
    ): Refusal? {
        val target = mainTarget ?: return Refusal.NOT_RUNNING
        val project = log.session(sessionId)?.projectPath
        val hooksMissing = project != null && !hooksPresent(project)
        val ready = if (hooksMissing) null else readiness(target)
        return when (ready) {
            null -> {
                Refusal.NO_HOOKS
            }

            is Readiness.Refused -> {
                ready.reason
            }

            Readiness.Busy -> {
                enqueue(text, clientId, deviceId, images)
                null
            }

            // Prompts go in the order you sent them: one already waiting goes first.
            Readiness.Ready -> {
                if (queue.isNotEmpty()) {
                    enqueue(text, clientId, deviceId, images)
                    null
                } else {
                    val expectation = ExpectedPrompt(target.paneId, text, clientId, images)
                    typeIt(target, expectation) {}.also { refused ->
                        if (refused == null) scope.launch { confirm(expectation, clientId) }
                    }
                }
            }
        }
    }

    private suspend fun readiness(target: PaneTarget): Readiness =
        guard.readiness(target, approvals.hasPendingFor(target.paneId), turnOpen(target.paneId))

    /** Whether the hooks opened a turn in [paneId] that has not ended. Only a turn ends a `busy` wait (ADR 0018). */
    private fun turnOpen(paneId: String): Boolean = mainPane?.takeIf { it.paneId == paneId }?.inTurn == true

    /** A project the installer cannot read, for example one that is not a folder, has no hooks either. */
    private suspend fun hooksPresent(project: String): Boolean =
        try {
            hooksInstalled(project)
        } catch (_: SessionException) {
            false
        }

    /**
     * Stops the session's loop. Pending approvals go back to the desk, a request still in the inbox is answered
     * "ask at the desk", and waiting prompts are not delivered.
     */
    suspend fun close() {
        loop.cancel()
        inbox.close()
        while (true) {
            val input = inbox.tryReceive().getOrNull() ?: break
            if (input is Input.Permission) input.raised.complete(null)
        }
        for (paneId in panes.keys.toList()) approvals.withdrawForPane(paneId, ApprovalOutcome.ASK_AT_DESK)
        for (cleared in signIns.clear(AuthOutcome.CANCELLED)) log.append(sessionId, cleared)
        while (true) {
            val next = queue.poll() ?: break
            next.registration?.close()
            delivery(next.clientId, DeliveryState.NOT_DELIVERED, Refusal.NOT_RUNNING)
        }
    }

    @Suppress("CyclomaticComplexMethod") // One branch per input; each hands off to its own function.
    private suspend fun handle(input: Input) {
        when (input) {
            is Input.Hook -> {
                onHook(input.envelope)
            }

            is Input.Permission -> {
                raise(input.envelope, input.raised)
            }

            is Input.FlushCard -> {
                panes[input.paneId]?.let { it.flush(input.toolUseId) }
            }

            is Input.StopDue -> {
                panes[input.paneId]?.let { pane -> checkStop(pane, input.generation) }
            }

            is Input.Statuses -> {
                watchScreens(input.screens)
                onStatuses(input.statuses, input.turns)
            }

            is Input.Found -> {
                onFoundPanes(input.panes)
            }

            is Input.Refresh -> {
                input.paneId?.let(panes::get)?.let { refreshState(it) }
            }

            Input.Tick -> {
                onTick()
            }

            Input.Rewrite -> {
                rewriteLivePanes()
            }

            Input.DrainDone -> {
                draining = false
            }

            Input.Restore -> {
                restore()
            }
        }
        settleSignIn()
        schedulePollIfNeeded()
    }

    /** Writes again the state and progress of every pane that runs Claude now. See [onRecreated]. */
    private suspend fun rewriteLivePanes() {
        for (pane in panes.values.filter { it.agentPid != null }) {
            pane.rewrite(approvals.hasPendingFor(pane.paneId), nowMs())
        }
    }

    @Suppress("CyclomaticComplexMethod") // One branch per hook event.
    private suspend fun onHook(envelope: HookEnvelope) {
        val event = envelope.event
        val name = event.str("hook_event_name") ?: return
        val pane = paneFor(envelope.pane)
        pane.lastHookAtMs = envelope.receivedAtMs
        envelope.agentPid?.let {
            pane.agentPid = it
            pane.hookPid = it
        }
        // A session's end says nothing about what the pane runs next, and can arrive after the next one's start.
        if (name != ClaudeHook.SESSION_END) {
            bindRecord(pane, event.str("session_id"), event.str("transcript_path"), event.str("source"), name)
        }
        event.str("permission_mode")?.let { updatePermissionMode(pane, it) }
        updateMainTarget()
        learnSubagents(pane, event)
        when (name) {
            ClaudeHook.USER_PROMPT_SUBMIT -> {
                onPrompt(pane, event.str("prompt").orEmpty(), event.str("prompt_id"), envelope.receivedAtMs)
            }

            ClaudeHook.MESSAGE_DISPLAY -> {
                onDisplay(pane, event, envelope.receivedAtMs)
            }

            ClaudeHook.PRE_TOOL_USE -> {
                onPreTool(pane, event, envelope.receivedAtMs)
            }

            ClaudeHook.POST_TOOL_USE -> {
                onPostTool(pane, event, failed = false, envelope.receivedAtMs)
            }

            ClaudeHook.POST_TOOL_USE_FAILURE -> {
                onPostTool(pane, event, failed = true, envelope.receivedAtMs)
            }

            ClaudeHook.POST_TOOL_BATCH -> {
                onBatch(pane, event)
            }

            ClaudeHook.STOP -> {
                // A subagent Claude Code lists as running shows as working, even one this bridge never saw start.
                pane.subagents.adoptRunning(event.arr(BACKGROUND_TASKS), envelope.receivedAtMs)
                // A subagent Claude Code no longer lists as running ended without a stop the bridge saw.
                PaneSubagents.runningIn(event.arr(BACKGROUND_TASKS))?.let { pane.settleSubagents(it) }
                onStop(pane, event.str("last_assistant_message"))
            }

            ClaudeHook.STOP_FAILURE -> {
                endTurn(pane, AgentState.ERROR, "The turn ended with an error.")
            }

            ClaudeHook.SUBAGENT_START, ClaudeHook.SUBAGENT_STOP -> {
                onSubagent(pane, name, event, envelope.receivedAtMs)
            }

            ClaudeHook.SESSION_END -> {
                // The agent's subagents end with it, and /clear ends them too.
                pane.settleSubagents()
                if (event.str("reason") != ClaudeHook.END_REASON_CLEAR) {
                    endTurn(pane, AgentState.DONE, "Claude Code exited.", ApprovalOutcome.ASK_AT_DESK)
                }
            }

            else -> {
                Unit
            }
        }
        pane.progress(approvals.hasPendingFor(pane.paneId), nowMs())
    }

    /**
     * A prompt reached the agent, from your phone or your desk. Either way it becomes a message with your text
     * and a stable id (see [PaneConversation.promptMessageId]). A phone prompt that was waiting to land is
     * delivered now, and one already marked not delivered is delivered late.
     */
    private suspend fun onPrompt(
        pane: PaneConversation,
        rawPrompt: String,
        promptId: String?,
        atMs: Long,
    ) {
        // A reply check still waiting from the last turn runs now, before the next turn begins.
        pane.stopCheck?.let { checkStop(pane, it.generation) }
        val prompt = unwrapPaste(rawPrompt)
        val waiting = expected.get()?.takeIf { it.paneId == pane.paneId && sameText(it.text, prompt) }
        val earlier = if (waiting == null) recentPrompt(pane.paneId, prompt) else null
        val phone = waiting ?: earlier
        pane.startTurn(atMs)
        val yours = sortPrompt(pane, prompt, promptId, fromPhone = phone != null)
        if (yours != null && phone?.logged?.compareAndSet(false, true) != false) {
            val fallback = phone?.let { "user:${it.clientId}" } ?: ("user:" + UUID.randomUUID())
            // A phone prompt with images shows them as you sent them, not as the paths or marks the agent reports.
            val content = phone?.takeIf { it.images.isNotEmpty() }?.let { userContent(it.text, it.images) }
            pane.userMessage(yours, pane.promptMessageId(promptId) ?: fallback, content)
        }
        landed(waiting, earlier)
        approvals.withdrawForPane(pane.paneId)
        pane.state(AgentState.WORKING, WORKING_DETAIL)
    }

    /**
     * What of [prompt] shows as yours. Messages from other agents in it show as notes from them, and Claude Code's
     * own notices not at all. A prompt from your phone is yours whatever it holds.
     */
    private suspend fun sortPrompt(
        pane: PaneConversation,
        prompt: String,
        promptId: String?,
        fromPhone: Boolean,
    ): String? {
        val sorted =
            if (fromPhone &&
                prompt.isNotBlank()
            ) {
                AgentPrompts.Prompt.Yours(prompt)
            } else {
                AgentPrompts.read(prompt)
            }
        return when (sorted) {
            is AgentPrompts.Prompt.Yours -> {
                sorted.text
            }

            is AgentPrompts.Prompt.FromAgents -> {
                pane.agentNotes(sorted.notes, promptId)
                sorted.rest
            }

            AgentPrompts.Prompt.Hidden -> {
                null
            }
        }
    }

    /** A phone prompt reached the agent: the one waiting now is confirmed, one already given up on is delivered. */
    private suspend fun landed(
        waiting: ExpectedPrompt?,
        earlier: ExpectedPrompt?,
    ) {
        if (waiting != null) {
            expected.compareAndSet(waiting, null)
            waiting.confirmed.complete(Unit)
        }
        if (earlier != null && earlier.failed && recent.remove(earlier)) {
            delivery(earlier.clientId, DeliveryState.DELIVERED)
        }
    }

    /** A phone prompt whose wait ended in the last minute with this text, in this pane. */
    private fun recentPrompt(
        paneId: String,
        prompt: String,
    ): ExpectedPrompt? {
        val now = nowMs()
        return recent.firstOrNull {
            it.paneId == paneId && now - it.finishedAtMs < RECENT_MS &&
                sameText(it.text, prompt)
        }
    }

    private suspend fun onDisplay(
        pane: PaneConversation,
        event: kotlinx.serialization.json.JsonObject,
        atMs: Long,
    ) {
        val messageId = event.str("message_id") ?: return
        val startsTurn = !pane.inTurn && pane.stopCheck == null
        pane.onDisplay(messageId, event.str("delta").orEmpty(), event.bool("final") == true, atMs)
        if (startsTurn) pane.state(AgentState.WORKING, WORKING_DETAIL)
        // The writing phase ends by itself once no batch came for a while.
        schedule(PaneConversation.WRITING_MS.milliseconds, Input.Refresh(pane.paneId))
    }

    private suspend fun onPreTool(
        pane: PaneConversation,
        event: kotlinx.serialization.json.JsonObject,
        atMs: Long,
    ) {
        val id = event.str("tool_use_id") ?: return
        // A step inside a subagent is not the main agent's turn: a background subagent works between turns.
        if (!pane.inTurn && event.str("agent_id") == null) {
            pane.startTurn(atMs)
            pane.state(AgentState.WORKING, WORKING_DETAIL)
        }
        val input = event.obj("tool_input") ?: EMPTY_OBJECT
        val subagent = pane.subagents.threadFor(event.str("agent_id"), event.str("agent_type"), atMs)
        pane.onPreTool(id, event.str("tool_name").orEmpty(), input, event.str("agent_type"), subagent)
        if (subagent != null) pane.restate()
        schedule(timing.orderWindow, Input.FlushCard(pane.paneId, id))
    }

    private suspend fun onPostTool(
        pane: PaneConversation,
        event: kotlinx.serialization.json.JsonObject,
        failed: Boolean,
        receivedAtMs: Long,
    ) {
        val id = event.str("tool_use_id") ?: return
        val name = event.str("tool_name").orEmpty()
        val input = event.obj("tool_input") ?: EMPTY_OBJECT
        val output = PaneConversation.outputOf(name, event, failed)
        val subagent = pane.subagents.threadFor(event.str("agent_id"), event.str("agent_type"), receivedAtMs)
        pane.onPostTool(id, name, input, event.str("agent_type"), output, failed, subagent)
        val outcome = if (failed) AuthOutcome.FAILED else AuthOutcome.COMPLETED
        for (payload in signIns.finished(id, outcome)) log.append(sessionId, payload)
        // The tool ran, so whoever answered, the desk did it first if a phone approval is still open.
        approvals.withdrawForTool(pane.paneId, id, name, input)
        if (name == ASK_USER_QUESTION && pane.requestedDetail == DESK_QUESTION) {
            pane.state(AgentState.WORKING, WORKING_DETAIL)
        }
        refreshState(pane)
    }

    private suspend fun onBatch(
        pane: PaneConversation,
        event: kotlinx.serialization.json.JsonObject,
    ) {
        val calls = event.arr("tool_calls") ?: return
        val refused = pane.onBatch(calls)
        for (call in calls.mapNotNull { it as? kotlinx.serialization.json.JsonObject }) {
            val id = call.str("tool_use_id") ?: continue
            if (id in refused) approvals.withdrawForTool(pane.paneId, id, call.str("tool_name"), call.obj("tool_input"))
        }
    }

    private suspend fun onStop(
        pane: PaneConversation,
        lastAssistantMessage: String?,
    ) {
        approvals.withdrawForPane(pane.paneId)
        val generation = pane.endTurn(lastAssistantMessage)
        pane.turnOver(AgentState.WAITING_ON_YOU, YOUR_TURN)
        if (generation != null) {
            schedule(timing.stopWait, Input.StopDue(pane.paneId, generation))
        } else {
            readRecord(pane)
        }
        drainQueue()
    }

    /**
     * The drift check (ADR 0013, "Risk"): the reply shown must be the agent's own final text. When batches
     * were missed, the record fills the gap, and failing that the `Stop` event's copy, with a note that Chat may
     * be incomplete. A record that disagrees with replies that did arrive whole is logged on your server, since
     * it means the record's shape changed and backfill would miss text.
     */
    private suspend fun checkStop(
        pane: PaneConversation,
        generation: Int,
    ) {
        val check = pane.stopCheck?.takeIf { it.generation == generation } ?: return
        pane.stopCheck = null
        val entries = readRecord(pane)
        val last = check.lastAssistantMessage
        val recordTexts = entries.filterIsInstance<RecordEntry.AssistantText>()
        if (pane.replyMatches(last, check.startedHere)) {
            val recordLast = recordTexts.lastOrNull()?.text
            if (recordLast != null && PaneConversation.normalize(recordLast) != PaneConversation.normalize(last)) {
                logger.warn("The session record of {} disagrees with the hooks. Backfill may miss text.", sessionId)
            }
            return
        }
        recordTexts.forEach { pane.fillReply(it.text, it.key) }
        if (!pane.replyMatches(last, check.startedHere)) {
            pane.fillReply(last)
            log.append(sessionId, EventPayload.ChatIncomplete(pane.threadId, REPLY_MISMATCH))
        }
    }

    private suspend fun raise(
        envelope: HookEnvelope,
        raised: CompletableDeferred<PendingPhoneApproval?>,
    ) {
        val event = envelope.event
        val pane = paneFor(envelope.pane)
        pane.lastHookAtMs = envelope.receivedAtMs
        // A permission request comes from the Claude in the pane, so it says which process that is, as any hook does.
        envelope.agentPid?.let {
            pane.agentPid = it
            pane.hookPid = it
        }
        updateMainTarget()
        val name = event.str("tool_name").orEmpty()
        val input = event.obj("tool_input") ?: EMPTY_OBJECT
        val toolCallId = pane.matchOpenTool(name, input)
        val approval =
            if (approvals.hasRoomFor(sessionId)) {
                approvals.build(sessionId, pane.paneId, name, input, toolCallId)
            } else {
                null
            }
        if (approval == null || raised.isCancelled) {
            raised.complete(null)
            // A question the phone cannot answer still waits on you, so the session must say so.
            if (approval == null && name == ASK_USER_QUESTION) pane.state(AgentState.WAITING_ON_YOU, DESK_QUESTION)
            return
        }
        if (toolCallId != null) pane.flush(toolCallId) else pane.pendingCard(approval.toolCallId, name, input)
        approval.expiresAtMs = nowMs() + timing.phoneDeadline.inWholeMilliseconds
        log.append(sessionId, approvalRequest(approval, approval.expiresAtMs))
        approvals.hold(approval)
        pane.state(AgentState.WAITING_ON_YOU, APPROVAL_DETAIL)
        pane.progress(approvalOpen = true, nowMs())
        if (!raised.complete(approval)) approvals.settle(approval.id, ApprovalOutcome.ASK_AT_DESK)
    }

    /** A subagent started or stopped. See [PaneSubagents]. */
    private suspend fun onSubagent(
        pane: PaneConversation,
        name: String,
        event: kotlinx.serialization.json.JsonObject,
        atMs: Long,
    ) {
        val agentId = event.str("agent_id")
        val type = event.str("agent_type")
        if (name == ClaudeHook.SUBAGENT_START) {
            agentId?.let { pane.subagents.start(it, type, pane.descriptionForStart(type), atMs) }
            pane.restate()
        } else {
            pane.onSubagentStop(agentId, type, event.str("last_assistant_message").orEmpty(), atMs)
        }
    }

    /**
     * What a hook event says about subagents besides its own kind: the pane's own agent type, which its internal
     * helpers share, and what each subagent was asked to do, from a background launch or the running tasks.
     */
    private suspend fun learnSubagents(
        pane: PaneConversation,
        event: kotlinx.serialization.json.JsonObject,
    ) {
        val hookName = event.str("hook_event_name")
        // The main agent's own events carry a type only under `--agent`. A subagent event always names a subagent.
        if (event.str("agent_id") == null && hookName !in SUBAGENT_EVENTS) {
            event.str("agent_type")?.let { pane.subagents.ownAgentType = it }
        }
        pane.subagents.describeFrom(event.arr(BACKGROUND_TASKS))
        val name = event.str("tool_name")
        val launched = (event["tool_response"] as? kotlinx.serialization.json.JsonObject)
        if (hookName == ClaudeHook.POST_TOOL_USE && (name == "Agent" || name == "Task")) {
            val agentId = launched?.str("agentId") ?: return
            val description = launched.str("description") ?: event.obj("tool_input")?.str("description") ?: return
            pane.subagents.describe(agentId, description)
        }
    }

    /**
     * Remembers the subagent threads an earlier run of the bridge wrote. One it left working stays working: a
     * restart says nothing about whether it still runs, and marking it done would show the session as waiting on
     * you while it works. The pane takes it back when it is next heard from ([paneFor]), and the next `Stop` that
     * no longer lists it, or its agent ending, settles it.
     */
    private suspend fun restore() {
        for (thread in log.threads(sessionId).filter { it.kind == ThreadKind.SUBAGENT }) {
            storedSubagents[thread.id] = thread
        }
    }

    /** Ends the pane's turn without a `Stop`: an error, an exit or an interrupt. */
    private suspend fun endTurn(
        pane: PaneConversation,
        state: AgentState,
        detail: String,
        outcome: ApprovalOutcome = ApprovalOutcome.WITHDRAWN,
    ) {
        approvals.withdrawForPane(pane.paneId, outcome)
        // When the agent itself is gone, so are its subagents.
        if (outcome == ApprovalOutcome.ASK_AT_DESK) pane.settleSubagents()
        pane.endTurn(null)
        pane.backfill(readRecord(pane))
        if (state == AgentState.WAITING_ON_YOU) pane.turnOver(state, detail) else pane.state(state, detail)
        pane.progress(approvalOpen = false, nowMs())
        drainQueue()
    }

    /** The pane's state and progress after something outside its hooks changed, such as an approval. */
    private suspend fun refreshState(pane: PaneConversation) {
        val approvalOpen = approvals.hasPendingFor(pane.paneId)
        // A dialog at the desk, or a question only the desk can answer, still waits on you.
        val deskWaits = pane.status?.status == AgentStatus.WAITING || pane.requestedDetail == DESK_QUESTION
        if (pane.inTurn && !approvalOpen && !deskWaits) {
            pane.state(AgentState.WORKING, WORKING_DETAIL)
        } else if (!pane.inTurn && !approvalOpen && pane.requestedDetail == APPROVAL_DETAIL) {
            // An approval a background subagent raised between turns was answered.
            pane.turnOver(AgentState.WAITING_ON_YOU, YOUR_TURN)
        }
        pane.progress(approvalOpen, nowMs())
    }

    /**
     * What the agent's own status says that hooks do not: an Esc at the desk ends a turn with no `Stop`, a
     * dialog with no phone approval waits on you, and a process that died ends its turn. For `busy`, see [onBusy].
     */
    @Suppress("CyclomaticComplexMethod") // One rule per status, each guarded by the same quiet check.
    private suspend fun onStatuses(
        found: Map<Long, AgentStatus>?,
        turns: Map<String, ScreenTurn>,
    ) {
        polling = false
        if (found == null) return
        val now = nowMs()
        for (pane in panes.values) {
            val pid = pane.agentPid ?: continue
            val status = found[pid]
            pane.status = status
            val quiet = now - pane.lastHookAtMs > timing.quiet.inWholeMilliseconds
            val approvalOpen = approvals.hasPendingFor(pane.paneId)
            if (!quiet || status?.status != AgentStatus.BUSY) pane.idleScreens = 0
            when {
                !quiet -> {
                    Unit
                }

                status == null && pane.inTurn -> {
                    endTurn(pane, AgentState.DONE, "Claude Code stopped.", ApprovalOutcome.ASK_AT_DESK)
                }

                status == null -> {
                    pane.settleSubagents()
                }

                pane.inTurn && status.status == AgentStatus.IDLE && !approvalOpen -> {
                    endTurn(pane, AgentState.WAITING_ON_YOU, "Stopped.")
                }

                pane.inTurn && status.status == AgentStatus.WAITING && !approvalOpen -> {
                    pane.state(AgentState.WAITING_ON_YOU, deskWaiting(status))
                }

                status.status == AgentStatus.BUSY -> {
                    onBusy(pane, approvalOpen, turns[pane.paneId], now)
                }
            }
            pane.progress(approvals.hasPendingFor(pane.paneId), now)
        }
        drainQueue()
    }

    /**
     * `busy` means a turn runs, or background work does after the turn ended (ADR 0018). While the hooks have a turn
     * open, the turn is working, unless the screen showed no turn running and counted background work on
     * [IDLE_SCREENS_TO_END] polls in a row: an Esc at the desk while background work runs, which sends no `Stop`.
     * Ending a turn needs that positive sign. An idle screen without it changes nothing. With no turn open, a screen
     * that shows a turn running starts one, for a turn the hooks did not report, such as one that started while the
     * bridge was down. `busy` alone starts nothing, and an unclear screen changes nothing.
     */
    private suspend fun onBusy(
        pane: PaneConversation,
        approvalOpen: Boolean,
        screen: ScreenTurn?,
        now: Long,
    ) {
        val ended = pane.inTurn && !approvalOpen && screen == ScreenTurn.BACKGROUND_WORK
        pane.idleScreens = if (ended) pane.idleScreens + 1 else 0
        when {
            pane.inTurn && approvalOpen -> {
                Unit
            }

            pane.idleScreens >= IDLE_SCREENS_TO_END -> {
                pane.idleScreens = 0
                endTurn(pane, AgentState.WAITING_ON_YOU, "Stopped.")
            }

            pane.inTurn -> {
                pane.state(AgentState.WORKING, WORKING_DETAIL)
            }

            pane.stopCheck == null && screen == ScreenTurn.RUNNING -> {
                pane.startTurn(now)
                pane.state(AgentState.WORKING, WORKING_DETAIL)
            }
        }
    }

    private fun onTick() {
        tickScheduled = false
        if (polling || !needsPoll()) return
        polling = true
        // A pane is read only while the session is on the allow-list.
        val allowed = allows(sessionId.removePrefix(TMUX_SESSION_PREFIX))
        // For a device code, only while a shell step is open.
        val commands =
            if (allowed) {
                panes.values.mapNotNull { pane -> pane.runningCommand()?.let { pane.paneId to it } }.toMap()
            } else {
                emptyMap()
            }
        val now = nowMs()
        val turnReads =
            if (allowed) {
                panes.values
                    .filter { screenMaySettle(it, now) }
                    .mapNotNull { pane -> pane.agentPid?.let { pane.paneId to it } }
                    .toMap()
            } else {
                emptyMap()
            }
        scope.launch { inbox.send(poll(commands, turnReads)) }
    }

    /**
     * One read of the statuses, and at most one read of each pane's text per poll. A pane is read for a shell step
     * in [commands], or for its turn when it is in [turnReads] and the status says `busy`. The turn is matched in
     * memory and only what it showed is kept. See [onBusy].
     */
    private suspend fun poll(
        commands: Map<String, String>,
        turnReads: Map<String, Long>,
    ): Input.Statuses {
        val found = statuses.statuses()
        val busy = turnReads.filterValues { found?.get(it)?.status == AgentStatus.BUSY }.keys
        val screens = mutableListOf<CommandScreen>()
        val turns = HashMap<String, ScreenTurn>()
        for (paneId in commands.keys + busy) {
            val text = readPane(paneId) ?: continue
            commands[paneId]?.let { screens += CommandScreen(paneId, it, text) }
            if (paneId in busy) turns[paneId] = turnOnScreen(text)
        }
        return Input.Statuses(found, screens, turns)
    }

    /** Whether a `busy` status may let the screen end or start the pane's turn. See [onBusy]. */
    private fun screenMaySettle(
        pane: PaneConversation,
        now: Long,
    ): Boolean {
        val quiet = now - pane.lastHookAtMs > timing.quiet.inWholeMilliseconds
        val settles = if (pane.inTurn) !approvals.hasPendingFor(pane.paneId) else pane.stopCheck == null
        return quiet && settles
    }

    /**
     * A shell command's hooks carry its output only once it has finished, and a device code is no use by then. So
     * while a command runs, the pane is read with each status poll, and a sign-in printed below the command's step
     * puts up a card. A screen read for a command that has since finished is ignored.
     *
     * This is one of the reader's uses of pane text, next to the send check and the turn read of [poll]. The text
     * is matched in memory and dropped: only the matched URL and code leave [DeviceCodeDetector.detectInPane], and
     * the text itself is never logged, stored or sent.
     */
    private suspend fun watchScreens(screens: List<CommandScreen>) {
        for (screen in screens) {
            if (panes[screen.paneId]?.isRunning(screen.toolUseId) != true) continue
            val found = signIns.seen(screen.toolUseId, DeviceCodeDetector.detectInPane(screen.text))
            for (payload in found) log.append(sessionId, payload)
        }
    }

    /** The pane's text, or null when it cannot be read. A failed read does nothing and the poll goes on. */
    @Suppress("TooGenericExceptionCaught") // Whatever tmux does, the poll goes on.
    private suspend fun readPane(paneId: String): String? =
        try {
            paneIo?.capture(paneId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.debug("The reader could not read pane {}: {}", paneId, failure.javaClass.simpleName)
            null
        }

    /**
     * The card goes away once the command that showed it is no longer running in any pane. Its own result clears it
     * in [onPostTool]. Anything else that closes the step, an interrupt, a refusal, the turn's end or an exit, cut it
     * off.
     */
    private suspend fun settleSignIn() {
        val source = signIns.activeSource ?: return
        if (panes.values.any { it.isRunning(source) }) return
        for (payload in signIns.finished(source, AuthOutcome.CANCELLED)) log.append(sessionId, payload)
    }

    private fun needsPoll(): Boolean =
        queue.isNotEmpty() || expected.get() != null ||
            panes.values.any { it.inTurn || it.status?.status == AgentStatus.WAITING || it.subagents.workingCount > 0 }

    private fun schedulePollIfNeeded() {
        if (tickScheduled || !needsPoll()) return
        tickScheduled = true
        schedule(timing.poll, Input.Tick)
    }

    private suspend fun onFoundPanes(found: List<FoundPane>) {
        val byId = found.associateBy(FoundPane::paneId)
        for (pane in found) {
            val conversation = paneFor(pane.paneId)
            val before = conversation.agentPid
            conversation.agentPid = conversation.hookPid?.takeIf { it in pane.candidates } ?: pane.agentPid
            if (pane.claudeSessionId != null) {
                val newProcess = before != conversation.agentPid
                bindRecord(conversation, pane.claudeSessionId, pane.recordPath?.toString(), null, null, newProcess)
            }
        }
        for (conversation in panes.values.filter { it.agentPid != null && it.paneId !in byId }) {
            if (conversation.inTurn) {
                endTurn(conversation, AgentState.DONE, "Claude Code exited.", ApprovalOutcome.ASK_AT_DESK)
            }
            conversation.settleSubagents()
            conversation.agentPid = null
            conversation.seenEmpty = true
        }
        promoteMain(found)
        updateMainTarget()
    }

    /**
     * When the main pane has no Claude any more and another pane does, that pane becomes the main thread. Its
     * conversation is not the one the main thread showed, so the main thread marks a new conversation.
     */
    private suspend fun promoteMain(found: List<FoundPane>) {
        val main = panes.values.firstOrNull { it.threadId == MAIN_THREAD }
        val next =
            found
                .sortedByDescending(FoundPane::isCurrent)
                .firstNotNullOfOrNull { panes[it.paneId] }
                ?.takeIf { main?.agentPid == null && it !== main } ?: return
        main?.threadId = next.threadId
        next.threadId = MAIN_THREAD
        if (main != null && hasChat(MAIN_THREAD)) {
            log.append(sessionId, EventPayload.ConversationStarted(MAIN_THREAD, ConversationStartReason.OTHER))
        }
    }

    private fun updateMainTarget() {
        val main = panes.values.firstOrNull { it.threadId == MAIN_THREAD }
        mainTarget = main?.agentPid?.let { PaneTarget(main.paneId, it) }
        mainPane = main
    }

    private suspend fun paneFor(paneId: String): PaneConversation {
        panes[paneId]?.let { return it.also { announce(it) } }
        val current = panes.values.firstOrNull { it.threadId == MAIN_THREAD }
        // A new pane takes the main thread from a main pane that a scan found with no Claude in it, as the scan's
        // promotion would, and the two swap threads. That is the case of a tmux session killed and made again under
        // the same name. The old pane keeps its state, on a worker thread announced once it is heard from again.
        val takesOver = current != null && current.seenEmpty
        if (current != null && takesOver) {
            current.threadId = "pane-" + nextWorker++
            current.announced = false
        }
        val threadId = if (current == null || takesOver) MAIN_THREAD else "pane-" + nextWorker++
        val pane = PaneConversation(paneId, threadId, sessionId, storedSubagents::get) { log.append(sessionId, it) }
        pane.inheritsChat = takesOver
        panes[paneId] = pane
        // What an earlier run stored belongs to the pane that ran it, not to one that takes its thread over.
        if (!takesOver) storedSubagents.values.filter { it.parentThreadId == threadId }.forEach(pane.subagents::resume)
        announce(pane)
        return pane
    }

    /** Announces the pane's worker thread the first time it is needed. The main thread needs no announcement. */
    private suspend fun announce(pane: PaneConversation) {
        if (pane.announced) return
        pane.announced = true
        if (pane.threadId == MAIN_THREAD) return
        log.append(
            sessionId,
            EventPayload.ThreadUpdated(
                AgentThread(
                    id = pane.threadId,
                    sessionId = sessionId,
                    parentThreadId = MAIN_THREAD,
                    kind = ThreadKind.WORKER,
                    title = "Claude in pane ${pane.paneId}",
                    status = AgentState.DONE,
                ),
            ),
        )
    }

    /**
     * Ties the pane to the agent session it now runs. A new session id means `/clear`, a resume, a fork or a
     * new process. The record is read from where the bridge stopped reading it last time, so a restart fills
     * exactly the gap. A record the bridge never read starts near its end (first attach), and a session that
     * just started has nothing to fill.
     */
    private suspend fun bindRecord(
        pane: PaneConversation,
        claudeSessionId: String?,
        recordPath: String?,
        source: String?,
        eventName: String?,
        newProcess: Boolean = false,
    ) {
        if (claudeSessionId == null || !movesTo(pane, claudeSessionId, eventName, newProcess)) return
        val previous = pane.claudeSessionId
        endAgentSession(pane, previous, eventName, source)
        previous?.let(pane::retire)
        pane.claudeSessionId = claudeSessionId
        // Before any backfill, which belongs to the new conversation.
        markNewConversation(pane, previous, source, eventName)
        val path = recordPath?.let { SessionRecord.safePath(it, recordRoot, homeDir) }
        if (path == null) {
            if (recordPath != null && warnedOutside.compareAndSet(false, true)) {
                logger.warn(
                    "The session record of {} is outside Claude Code's projects folder. Backfill is off.",
                    sessionId,
                )
            }
            return
        }
        pane.recordPath = path
        val fresh = eventName == ClaudeHook.SESSION_START && source in NEW_RECORD_SOURCES
        val saved = withContext(ioDispatcher) { offsets.get(path) }
        // What an earlier run showed after its last read of this record is in the record again. Skip it.
        if (saved != null) pane.seed(log.agentMessagesAfter(sessionId, saved.seq))
        val offset = saved?.offset ?: withContext(ioDispatcher) { startOffset(path, fresh) }
        pane.recordOffset = offset
        val checkpoint = RecordCheckpoint(offset, saved?.seq ?: log.lastSeq(sessionId))
        pane.recordSeq = checkpoint.seq
        withContext(ioDispatcher) { offsets.put(path, checkpoint) }
        if (!fresh) pane.backfill(readRecord(pane))
    }

    /**
     * Whether the pane now runs [claudeSessionId]. A late hook or a stale scan of a session the pane has left never
     * takes the pane back. A start hook can, and so can a scan that found a new process running it: both are a
     * resume of that session in this pane.
     */
    private fun movesTo(
        pane: PaneConversation,
        claudeSessionId: String,
        eventName: String?,
        newProcess: Boolean,
    ): Boolean {
        val retired =
            claudeSessionId in pane.retiredSessionIds && eventName != ClaudeHook.SESSION_START && !newProcess
        return claudeSessionId != pane.claudeSessionId && !retired
    }

    /**
     * The pane moved on to another agent session: what the last one left running ends with it. Held step cards and
     * unfinished replies go out now, so nothing of the old conversation is written after its marker.
     */
    private suspend fun endAgentSession(
        pane: PaneConversation,
        previous: String?,
        eventName: String?,
        source: String?,
    ) {
        val started = eventName == ClaudeHook.SESSION_START
        // A compaction carries on the same conversation, even mid-turn under a new id: the pane only rebinds.
        if (started && source == ClaudeHook.SOURCE_COMPACT) return
        if (previous != null) {
            // The old agent session is over even when no hook said so, for example after Claude Code was killed
            // and started again before a scan noticed. Its turn ends and its approvals go back to the desk.
            if (pane.inTurn) {
                endTurn(pane, AgentState.DONE, endedDetail(source.takeIf { started }), ApprovalOutcome.ASK_AT_DESK)
            } else {
                approvals.withdrawForPane(pane.paneId, ApprovalOutcome.ASK_AT_DESK)
                pane.endTurn(null)
            }
        } else if (pane.inTurn && started) {
            pane.endTurn(null)
        }
        // Subagents belong to the agent session that started them. After a restart, the ones an earlier run left
        // working end when a new conversation starts in the pane.
        if (previous != null || (started && source in NEW_CONVERSATION_SOURCES)) pane.settleSubagents()
    }

    /** What the thread says when a new conversation ends a turn the old one left open, by the start hook's source. */
    private fun endedDetail(source: String?): String =
        when (source) {
            ClaudeHook.SOURCE_CLEAR -> "The conversation was cleared."
            ClaudeHook.SOURCE_STARTUP -> "Claude Code exited."
            else -> "Claude Code moved to another conversation."
        }

    /**
     * Whether [threadId] has chat to fold. The log is asked at most once per thread in a run: chat written after that
     * goes through [log] and lands in [threadsWithChat].
     */
    private suspend fun hasChat(threadId: String): Boolean {
        if (threadId !in threadsWithChat && threadsAskedOfLog.add(threadId) && log.hasChat(sessionId, threadId)) {
            threadsWithChat += threadId
        }
        return threadId in threadsWithChat
    }

    /**
     * Tells the app that the pane's thread now shows a new conversation, so it folds what came before. A pane that
     * had one agent session and now has another always counts: `/clear`, a fresh `claude` after the last one
     * exited, or a resume. With no earlier id, which is how every pane starts after a bridge restart, only a start
     * hook counts, because then the conversation begins now. A pane first seen mid-conversation gets no marker.
     * A compaction carries on the same conversation, whatever id it reports. A thread with no chat yet has nothing
     * to fold and gets no marker, so an app that predates the marker never shows it for a session's first start.
     */
    private suspend fun markNewConversation(
        pane: PaneConversation,
        previous: String?,
        source: String?,
        eventName: String?,
    ) {
        val started = eventName == ClaudeHook.SESSION_START
        val compaction = started && source == ClaudeHook.SOURCE_COMPACT
        val known = previous != null || pane.inheritsChat || (started && source in NEW_CONVERSATION_SOURCES)
        pane.inheritsChat = false
        if (compaction || !known || !hasChat(pane.threadId)) return
        // From the scan, or from a hook other than the start, the bridge sees the change without being told how.
        val reason =
            when (source.takeIf { started }) {
                ClaudeHook.SOURCE_CLEAR -> ConversationStartReason.CLEAR
                ClaudeHook.SOURCE_STARTUP -> ConversationStartReason.STARTUP
                ClaudeHook.SOURCE_RESUME -> ConversationStartReason.RESUME
                else -> ConversationStartReason.OTHER
            }
        log.append(sessionId, EventPayload.ConversationStarted(pane.threadId, reason))
    }

    /** Where reading a record the bridge never read starts: at its end when it is new, or near its end. */
    private fun startOffset(
        path: Path,
        fresh: Boolean,
    ): Long = if (fresh) SessionRecord.size(path) ?: 0 else SessionRecord.tailOffset(path) ?: 0

    /** Reads what the record gained since the last read, and remembers how far it got. */
    private suspend fun readRecord(pane: PaneConversation): List<RecordEntry> {
        val path = pane.recordPath ?: return emptyList()
        val chunk = withContext(ioDispatcher) { SessionRecord.read(path, pane.recordOffset ?: 0) }
        if (chunk != null) {
            // The checkpoint moves only with the offset: a reply shown while the record had nothing new is not in
            // it yet, so after a restart it must still count as shown.
            if (chunk.nextOffset != pane.recordOffset) pane.recordSeq = log.lastSeq(sessionId)
            pane.recordOffset = chunk.nextOffset
            val checkpoint = RecordCheckpoint(chunk.nextOffset, pane.recordSeq)
            withContext(ioDispatcher) { offsets.put(path, checkpoint) }
        }
        return chunk?.entries.orEmpty()
    }

    private suspend fun updatePermissionMode(
        pane: PaneConversation,
        mode: String,
    ) {
        pane.permissionMode = mode
        if (pane.threadId == MAIN_THREAD && permissionMode != mode) {
            permissionMode = mode
            log.session(sessionId)?.let { session ->
                val updated = present(session.copy(permissionMode = mode, terminal = true))
                log.append(sessionId, EventPayload.SessionUpdated(updated))
            }
        }
    }

    private suspend fun enqueue(
        text: String,
        clientId: String,
        deviceId: String?,
        images: List<ResolvedImage>,
    ) {
        if (queue.size >= MAX_QUEUED) {
            throw SessionException.Conflict(
                SendRefusal.QUEUE_FULL,
                "Three messages are already waiting. Try again when the agent is free.",
            )
        }
        val queued = QueuedPrompt(text, clientId, nowMs(), images)
        queue.add(queued)
        if (deviceId != null && registry != null) {
            queued.registration = registry.register(deviceId, QUEUED_KIND) { drop(queued, Refusal.REVOKED) }
        }
        delivery(clientId, DeliveryState.QUEUED)
        inbox.trySend(Input.Tick)
    }

    /** Takes [queued] out of the queue as not delivered, unless it already left it. */
    private suspend fun drop(
        queued: QueuedPrompt,
        refusal: Refusal,
    ) {
        if (!queue.remove(queued)) return
        queued.registration?.close()
        delivery(queued.clientId, DeliveryState.NOT_DELIVERED, refusal)
    }

    /** Types the waiting prompts, oldest first, once the agent takes input. Runs on its own, one drain at a time. */
    private fun drainQueue() {
        if (draining || queue.isEmpty()) return
        draining = true
        scope.launch {
            try {
                sendLock.withLock { deliverQueued() }
            } finally {
                inbox.trySend(Input.DrainDone)
            }
        }
    }

    private suspend fun deliverQueued() {
        while (deliverNext()) Unit
    }

    /** Delivers or settles the oldest waiting prompt. False when there is none, or it has to wait longer. */
    private suspend fun deliverNext(): Boolean {
        val next = queue.peek() ?: return false
        val target = mainTarget
        val expired = nowMs() - next.queuedAtMs > timing.queueMaxAge.inWholeMilliseconds
        val ready =
            when {
                expired -> Readiness.Refused(Refusal.EXPIRED)
                target == null -> Readiness.Refused(Refusal.NOT_RUNNING)
                else -> readiness(target)
            }
        return when {
            ready == Readiness.Busy -> {
                false
            }

            // A dialog closes on its own. Anything else will not get better by waiting.
            ready is Readiness.Refused && ready.reason.code == Refusal.WAITING.code -> {
                false
            }

            ready is Readiness.Refused -> {
                drop(next, ready.reason)
                true
            }

            else -> {
                // A revoke may have taken it out of the queue a moment ago.
                if (queue.remove(next)) typeQueued(next, checkNotNull(target))
                true
            }
        }
    }

    private suspend fun typeQueued(
        next: QueuedPrompt,
        target: PaneTarget,
    ) {
        next.registration?.close()
        val expectation = ExpectedPrompt(target.paneId, next.text, next.clientId, next.images)
        val refusal = typeIt(target, expectation) {}
        if (refusal != null) {
            delivery(next.clientId, DeliveryState.NOT_DELIVERED, refusal)
        } else {
            confirm(expectation, next.clientId)
        }
    }

    private suspend fun typeIt(
        target: PaneTarget,
        expectation: ExpectedPrompt,
        beforeEnter: suspend () -> Unit,
    ): Refusal? {
        val refusal =
            guard.type(
                target,
                expectation.text,
                { approvals.hasPendingFor(target.paneId) },
                { turnOpen(target.paneId) },
                expectation.images.map { it.image.path.toString() },
            ) {
                expected.set(expectation)
                beforeEnter()
            }
        if (refusal != null) expected.compareAndSet(expectation, null)
        return refusal
    }

    /**
     * Waits for a sign that the prompt landed: its `UserPromptSubmit`, or for a `!` line or a slash command,
     * which may start no turn, the input box clearing.
     */
    private suspend fun confirm(
        expectation: ExpectedPrompt,
        clientId: String,
    ) {
        // With an image first, a leading `!` or `/` is not the start of the box, so the prompt starts a turn.
        val local =
            expectation.images.isEmpty() && (expectation.text.startsWith("!") || expectation.text.startsWith("/"))
        val landed =
            withTimeoutOrNull(timing.confirmWait) {
                if (local) {
                    while (!expectation.confirmed.isCompleted) {
                        delay(timing.boxPoll)
                        if (guard.boxIsEmpty(expectation.paneId)) break
                    }
                } else {
                    expectation.confirmed.await()
                }
            } != null
        expected.compareAndSet(expectation, null)
        expectation.failed = !landed
        expectation.finishedAtMs = nowMs()
        recent.addLast(expectation)
        while (recent.size > MAX_RECENT) recent.pollFirst()
        if (landed) {
            // A shell line or a local command starts no turn, so no hook writes its message.
            if (expectation.logged.compareAndSet(false, true)) userMessage(expectation, clientId)
            delivery(clientId, DeliveryState.DELIVERED)
        } else {
            delivery(clientId, DeliveryState.NOT_DELIVERED, Refusal.NOT_CONFIRMED)
        }
    }

    private suspend fun userMessage(
        expectation: ExpectedPrompt,
        clientId: String,
    ) {
        val content = userContent(expectation.text, expectation.images)
        log.append(sessionId, EventPayload.Message("user:$clientId", MAIN_THREAD, MessageRole.USER, content))
    }

    private suspend fun delivery(
        clientId: String,
        state: DeliveryState,
        refusal: Refusal? = null,
    ) {
        val payload = EventPayload.PromptDelivery(clientId, MAIN_THREAD, state, refusal?.code, refusal?.message)
        log.append(sessionId, payload)
    }

    private fun schedule(
        after: Duration,
        input: Input,
    ) {
        scope.launch {
            delay(after)
            inbox.trySend(input)
        }
    }

    private fun deskWaiting(status: AgentStatus) =
        status.waitingFor?.let { "Waiting at the desk: $it." } ?: "Waiting at the desk."

    companion object {
        const val MAIN_THREAD = "main"
        const val MAX_QUEUED = 3

        /** How many polls in a row must show no turn running before a `busy` turn ends. One frame may be half drawn. */
        private const val IDLE_SCREENS_TO_END = 2
        private const val QUEUED_KIND = "queued-prompt"

        private const val MAX_RECENT = 5
        private const val RECENT_MS = 60_000L

        /** The [EventPayload.ChatIncomplete] reason when the reply shown does not match the agent's own. */
        const val REPLY_MISMATCH = "reply_mismatch"
        private const val WORKING_DETAIL = "Working"
        private const val YOUR_TURN = PaneConversation.YOUR_TURN
        private const val BACKGROUND_TASKS = "background_tasks"
        private val SUBAGENT_EVENTS = setOf(ClaudeHook.SUBAGENT_START, ClaudeHook.SUBAGENT_STOP)
        private const val APPROVAL_DETAIL = "Waiting for your approval"
        private const val DESK_QUESTION = "A question is waiting in Terminal"
        private val NEW_RECORD_SOURCES = setOf(ClaudeHook.SOURCE_STARTUP, ClaudeHook.SOURCE_CLEAR)

        /** The thread an event adds chat to: a message or a step. Null for anything else. */
        fun chatThreadOf(payload: EventPayload): String? =
            when (payload) {
                is EventPayload.Message -> payload.threadId
                is EventPayload.MessageDelta -> payload.threadId
                is EventPayload.ToolCall -> payload.threadId
                else -> null
            }

        /** `SessionStart.source` values that begin a conversation in the pane, as opposed to continuing one. */
        private val NEW_CONVERSATION_SOURCES =
            setOf(ClaudeHook.SOURCE_STARTUP, ClaudeHook.SOURCE_CLEAR, ClaudeHook.SOURCE_RESUME)
        private val PASTED = Regex("^<pasted_content[^>]*>(.*)</pasted_content[^>]*>$", RegexOption.DOT_MATCHES_ALL)
        private val logger = LoggerFactory.getLogger(TmuxChatSession::class.java)

        /** The text inside the wrapper Claude Code puts around pasted text, or the prompt as it is. */
        fun unwrapPaste(prompt: String): String = PASTED.find(prompt.trim())?.groupValues?.get(1) ?: prompt

        /** Whether a prompt the agent received is the one the bridge typed. Claude turns a tab into spaces. */
        fun sameText(
            typed: String,
            received: String,
        ): Boolean = PaneConversation.normalize(received).contains(PaneConversation.normalize(typed))
    }
}
