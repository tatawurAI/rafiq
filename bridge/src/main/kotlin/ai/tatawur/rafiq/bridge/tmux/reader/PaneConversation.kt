package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.protocol.TurnPhase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/**
 * One Claude Code pane's conversation, turned into Rafiq events on one thread, with a thread of its own for each
 * subagent ([subagents]). Not thread-safe: the session that owns it calls it from one coroutine at a time.
 *
 * Order within a turn: hooks run side by side, so the text an agent writes before a step can reach the bridge
 * just after the step's `PreToolUse`. A step's card is therefore held back for a moment ([held]) and text that
 * arrives meanwhile is written first. A card goes out when its window ends, when its result arrives, when an
 * approval for it is raised, or when the turn ends.
 */
@Suppress("TooManyFunctions") // One handler per hook event, kept together so the mapping reads top to bottom.
internal class PaneConversation(
    val paneId: String,
    var threadId: String,
    sessionId: String,
    storedThread: (threadId: String) -> AgentThread? = { null },
    private val out: suspend (EventPayload) -> Unit,
) {
    /** The pane's subagents. Their steps go to their own threads, and the pane's thread reads as working meanwhile. */
    val subagents = PaneSubagents(sessionId, { threadId }, storedThread, out)

    var claudeSessionId: String? = null

    /**
     * True when the pane took over a thread whose chat came from another pane, until its first agent session binds.
     * That session is a new conversation on the thread, however the bridge learns of it.
     */
    var inheritsChat = false

    /** Agent sessions this pane has moved on from, newest last. A late hook from one of them never rebinds it. */
    val retiredSessionIds: Set<String> get() = retired

    private val retired = LinkedHashSet<String>()

    /** Remembers [sessionId] as one the pane has left, keeping only the most recent few. */
    fun retire(sessionId: String) {
        retired.remove(sessionId)
        retired.add(sessionId)
        while (retired.size > MAX_RETIRED) retired.remove(retired.first())
    }

    var agentPid: Long? = null
        set(value) {
            field = value
            if (value != null) seenEmpty = false
        }

    /**
     * True once a scan found no Claude in this pane, until one is seen in it again. Only then may a new pane take
     * its thread: a pane whose pid is merely not known yet, or whose Claude is restarting, keeps it.
     */
    var seenEmpty = false

    /** False until the pane's thread, when it is a worker thread, has been announced with a `thread_updated`. */
    var announced = false

    /** The agent pid the hooks last reported. The scan may see other `claude` processes in the pane. */
    var hookPid: Long? = null
    var recordPath: Path? = null

    /** The byte offset in [recordPath] up to which the record has been read. Null before the first read. */
    var recordOffset: Long? = null

    /** The session's event `seq` when [recordOffset] last moved. See [RecordCheckpoint.seq]. */
    var recordSeq: Long = 0
    var permissionMode: String? = null
    var lastHookAtMs: Long = 0

    /** The agent's own status from its session list, as last seen. */
    var status: AgentStatus? = null

    /** How many status polls in a row found the agent `busy` in a turn while its screen showed only background work. */
    var idleScreens = 0

    /** When the running turn started, or null between turns. The send guard reads it from another coroutine. */
    @Volatile var turnStartedAtMs: Long? = null
        private set

    val inTurn: Boolean get() = turnStartedAtMs != null

    /** The text of a turn that ended with a `Stop`, kept until its reply is checked. See [StopCheck]. */
    var stopCheck: StopCheck? = null

    private val streaming = LinkedHashMap<String, StringBuilder>()
    private var lastFinalText: String? = null
    private var lastWriteAtMs: Long? = null
    private val openTools = LinkedHashMap<String, OpenTool>()
    private val held = LinkedHashSet<String>()
    private val shownTexts = ArrayDeque<String>()

    /** The replies shown in the current turn, for the drift check, which is per turn. */
    private val turnTexts = mutableSetOf<String>()

    /** Ids of replies filled from the record or the `Stop` event, so the same block is never filled twice. */
    private val filledIds = ArrayDeque<String>()

    /** Replies an earlier run of the bridge already put in the log. A backfill after a restart skips them. */
    private val seededTexts = mutableSetOf<String>()
    private val shownTools = ArrayDeque<String>()
    private val shownPrompts = ArrayDeque<String>()
    private val lastProgress = HashMap<String, EventPayload.TurnProgress>()
    private var lastState: Pair<AgentState, String?>? = null

    /** The state the turn asked for. See [turnOver]. */
    private var requested: RequestedState? = null

    /** The detail of the state the turn last asked for, before any subagent overrode it. */
    val requestedDetail: String? get() = requested?.detail

    private class RequestedState(
        val state: AgentState,
        val detail: String?,
        /** True when nothing waits on you, so a working subagent keeps the thread working. */
        val yieldsToSubagents: Boolean,
    )

    /** One step that has started. [subagentThread] is the subagent's thread, or null for the pane's own. */
    private class OpenTool(
        val name: String,
        val input: JsonObject,
        val agentType: String?,
        val subagentThread: String?,
    )

    /** What [StopCheck] compares when the wait after a `Stop` is over. */
    class StopCheck(
        val lastAssistantMessage: String,
        val generation: Int,
        /** False when the turn began before this run of the bridge, so part of its reply is from the earlier run. */
        val startedHere: Boolean = true,
    )

    private var startedHere = false

    private var stopGeneration = 0

    fun startTurn(atMs: Long) {
        if (inTurn) return
        turnStartedAtMs = atMs
        lastFinalText = null
        turnTexts.clear()
        startedHere = true
        lastWriteAtMs = null
    }

    /**
     * Your prompt as a message: [text], or [content] when the prompt came from your phone with images. An id already
     * written is not written again, so a backfill never doubles it.
     */
    suspend fun userMessage(
        text: String,
        id: String = "user:" + UUID.randomUUID(),
        content: List<ContentBlock>? = null,
    ) {
        if (id in shownPrompts) return
        remember(shownPrompts, id)
        out(EventPayload.Message(id, threadId, MessageRole.USER, content ?: listOf(ContentBlock.Text(text))))
    }

    /**
     * Messages other agents sent the session, each as a note from its sender on this thread, not as yours. With
     * [promptId] the notes' ids are stable, so a backfill never doubles them.
     */
    suspend fun agentNotes(
        notes: List<AgentPrompts.AgentNote>,
        promptId: String?,
    ) {
        notes.forEachIndexed { index, note ->
            // Without a prompt id the note's own words make the id, so the record never shows it twice.
            val id =
                promptId?.let { "note:${claudeSessionId.orEmpty()}:$it:$index" }
                    ?: "note:${claudeSessionId.orEmpty()}:${digest(note.from, note.text, index)}"
            if (id !in shownPrompts) {
                remember(shownPrompts, id)
                val content = listOf(ContentBlock.Markdown(note.markdown))
                out(EventPayload.Message(id, threadId, MessageRole.SYSTEM, content))
            }
        }
    }

    private fun digest(
        from: String,
        text: String,
        index: Int,
    ): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("$from\u0000$text\u0000$index".toByteArray())
            .take(DIGEST_BYTES)
            .joinToString("") { "%02x".format(it) }

    /**
     * The stable id of a prompt's message: `user:<agent session id>:<prompt id>`. The hook and the record carry
     * the same prompt id, so the live message and a backfilled one are the same message.
     */
    fun promptMessageId(promptId: String?): String? = promptId?.let { "user:${claudeSessionId.orEmpty()}:$it" }

    /** One `MessageDisplay` batch. The message ends with the batch marked final, whose delta may be empty. */
    suspend fun onDisplay(
        messageId: String,
        delta: String,
        final: Boolean,
        atMs: Long,
    ) {
        if (!inTurn && stopCheck == null) startTurn(atMs)
        lastWriteAtMs = atMs
        val id = "claude:${claudeSessionId.orEmpty()}:$messageId"
        val soFar = streaming[messageId]
        when {
            soFar == null && final -> {
                finishMessage(id, delta)
            }

            soFar == null -> {
                streaming[messageId] = StringBuilder(delta)
                out(agentMessage(id, delta, isStreaming = true))
            }

            else -> {
                soFar.append(delta)
                if (final) {
                    streaming.remove(messageId)
                    finishMessage(id, soFar.toString())
                } else if (delta.isNotEmpty()) {
                    out(EventPayload.MessageDelta(messageId = id, threadId = threadId, text = delta))
                }
            }
        }
    }

    private suspend fun finishMessage(
        id: String,
        text: String,
    ) {
        lastFinalText = text
        remember(shownTexts, normalize(text))
        turnTexts += normalize(text)
        out(agentMessage(id, text, isStreaming = false))
    }

    /** The newest shell command still running, by its tool use id, or null when none is. */
    fun runningCommand(): String? =
        openTools.entries.lastOrNull { toolKind(it.value.name) == ToolCallKind.COMMAND }?.key

    /** Whether the step [toolUseId] is still running. */
    fun isRunning(toolUseId: String): Boolean = toolUseId in openTools

    /** A step started. Its card is held until [flush] lets it out. [subagentThread] is where it goes, if not here. */
    fun onPreTool(
        toolUseId: String,
        name: String,
        input: JsonObject,
        agentType: String?,
        subagentThread: String? = null,
    ) {
        openTools[toolUseId] = OpenTool(name, input, agentType.takeIf { subagentThread == null }, subagentThread)
        held += toolUseId
    }

    /**
     * What the main agent asked a starting subagent of [agentType] to do, from the one `Agent` step still open
     * for that type. Null when there is none, or several, since the hooks do not say which one started.
     */
    fun descriptionForStart(agentType: String?): String? =
        openTools.values
            .filter {
                it.subagentThread == null && it.name in AGENT_TOOLS && it.input.str(
                    "subagent_type",
                ) == agentType
            }.singleOrNull()
            ?.input
            ?.str("description")

    /** Writes the held cards in order, up to and including [upTo], or all of them when it is null. */
    suspend fun flush(upTo: String? = null) {
        if (upTo != null && upTo !in held) return
        val iterator = held.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            iterator.remove()
            openTools[id]?.let { tool ->
                out(card(id, tool, ToolCallStatus.IN_PROGRESS, null))
            }
            if (id == upTo) return
        }
    }

    /** The latest step still running with this name and input, for tying an approval to its card. */
    fun matchOpenTool(
        name: String,
        input: JsonObject,
    ): String? = openTools.entries.lastOrNull { it.value.name == name && it.value.input == input }?.key

    /** A card for a request that matched no step, so the approval has a card to sit on. */
    suspend fun pendingCard(
        id: String,
        name: String,
        input: JsonObject,
    ) {
        out(card(id, OpenTool(name, input, null, null), ToolCallStatus.PENDING, null))
    }

    /** A step finished, or failed. A step the bridge never saw start gets its card from this event alone. */
    suspend fun onPostTool(
        toolUseId: String,
        name: String,
        input: JsonObject,
        agentType: String?,
        output: String?,
        failed: Boolean,
        subagentThread: String? = null,
    ) {
        flush(toolUseId)
        val tool =
            openTools.remove(toolUseId)
                ?: OpenTool(name, input, agentType.takeIf { subagentThread == null }, subagentThread)
        val status = if (failed) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED
        out(card(toolUseId, tool, status, output))
        remember(shownTools, toolUseId)
    }

    /**
     * The batch that closes a group of steps. A step that a hook or the desk refused reports no result of its
     * own, and its refusal text is only here. Returns the ids of those refused steps.
     */
    suspend fun onBatch(calls: JsonArray): List<String> {
        val refused = calls.mapNotNull { it as? JsonObject }.filter { it.str("tool_use_id") in openTools }
        for (call in refused) {
            val text = (call["tool_response"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val input = call.obj("tool_input") ?: EMPTY_OBJECT
            onPostTool(call.str("tool_use_id").orEmpty(), call.str("tool_name").orEmpty(), input, null, text, true)
        }
        return refused.mapNotNull { it.str("tool_use_id") }
    }

    /** A subagent finished. Its last text is its reply, on its own thread. Its steps still open were cut off. */
    suspend fun onSubagentStop(
        agentId: String?,
        agentType: String?,
        text: String,
        atMs: Long,
    ) {
        val thread = subagents.threadFor(agentId, agentType, atMs)
        if (thread != null) {
            flush()
            openTools.entries.removeAll { it.value.subagentThread == thread }
        }
        subagents.stop(agentId, agentType, text, atMs)
        restate()
    }

    /** Ends every working subagent except those in [keep], and the steps they left open. */
    suspend fun settleSubagents(keep: Set<String> = emptySet()) {
        val ending = subagents.all.filter { it.status == AgentState.WORKING && it.agentId !in keep }
        if (ending.isEmpty()) return
        flush()
        val threads = ending.map { it.threadId }.toSet()
        openTools.entries.removeAll { it.value.subagentThread in threads }
        subagents.settle(keep)
        restate()
    }

    /**
     * The turn ended. Every held card goes out, and a message whose final batch never came is written whole as
     * far as it got. [lastAssistantMessage] is kept for the reply check when the turn ended with a `Stop`.
     *
     * @return the generation of the stop check to schedule, or null when there is nothing to check.
     */
    suspend fun endTurn(lastAssistantMessage: String?): Int? {
        flush()
        // A step still open when the turn ends was interrupted. It must not show as the next turn's step. A
        // subagent's steps are its own: one running in the background goes on after the turn.
        openTools.entries.removeAll { it.value.subagentThread == null }
        for ((messageId, text) in streaming) {
            finishMessage("claude:${claudeSessionId.orEmpty()}:$messageId", text.toString())
        }
        streaming.clear()
        turnStartedAtMs = null
        val here = startedHere
        startedHere = false
        if (lastAssistantMessage.isNullOrBlank()) return null
        stopCheck = StopCheck(lastAssistantMessage, ++stopGeneration, here)
        return stopGeneration
    }

    /** Whether the last reply shown matches the agent's own final text. */
    fun replyMatches(
        lastAssistantMessage: String,
        startedHere: Boolean = true,
    ): Boolean =
        normalize(lastFinalText.orEmpty()) == normalize(lastAssistantMessage) ||
            normalize(lastAssistantMessage) in turnTexts ||
            (!startedHere && normalize(lastAssistantMessage) in seededTexts)

    /**
     * Replies an earlier run of the bridge showed after it last read the record. See [ReaderLog.agentMessagesAfter].
     * A reply filled from the record is known by its id, which holds the record key. A reply shown live has no
     * record key yet, so it is known by its text, and only those after the checkpoint count, so an older reply with
     * the same words does not hide a new one.
     */
    fun seed(messages: List<Pair<String, String>>) {
        for ((id, text) in messages) {
            if (id.startsWith(FILL_PREFIX)) remember(filledIds, id) else seededTexts += normalize(text)
        }
    }

    /**
     * Writes a reply taken from somewhere other than the live batches: the record, or the `Stop` event. Skipped
     * when this turn already showed it, or the same record block was filled before.
     * [key] is the record block's stable key, which also makes the message id stable.
     */
    suspend fun fillReply(
        text: String,
        key: String? = null,
    ) {
        val id = FILL_PREFIX + (key ?: UUID.randomUUID().toString())
        if (normalize(text) in turnTexts || id in filledIds) return
        remember(filledIds, id)
        finishMessage(id, text)
    }

    /** A prompt from the record: yours as your message, other agents' as notes, background notices not at all. */
    private suspend fun backfillPrompt(entry: RecordEntry.UserPrompt) {
        // Shown live already, as yours: a prompt from your phone stays yours whatever it holds.
        if (promptMessageId(entry.promptId)?.let { it in shownPrompts } == true) return
        val text =
            when (val prompt = AgentPrompts.read(entry.text)) {
                is AgentPrompts.Prompt.Yours -> {
                    prompt.text
                }

                is AgentPrompts.Prompt.FromAgents -> {
                    if (entry.promptId != null || !inTurn) agentNotes(prompt.notes, entry.promptId)
                    prompt.rest
                }

                AgentPrompts.Prompt.Hidden -> {
                    null
                }
            } ?: return
        val id = promptMessageId(entry.promptId)
        if (id != null) {
            userMessage(text, id)
        } else if (!inTurn) {
            userMessage(text)
        }
    }

    /**
     * Writes what the record holds that Chat has not shown yet: prompts, replies and finished steps. Steps
     * whose card is already out and texts already shown are skipped.
     */
    suspend fun backfill(entries: List<RecordEntry>) {
        val uses = entries.filterIsInstance<RecordEntry.ToolUse>().associateBy(RecordEntry.ToolUse::id)
        for (entry in entries) {
            when (entry) {
                is RecordEntry.UserPrompt -> {
                    backfillPrompt(entry)
                }

                is RecordEntry.AssistantText -> {
                    // A reply an earlier run of the bridge showed live is in the record too, under another id.
                    if (normalize(entry.text) !in seededTexts) fillReply(entry.text, entry.key)
                }

                is RecordEntry.ToolUse -> {
                    Unit
                }

                is RecordEntry.ToolResult -> {
                    backfillStep(entry, uses[entry.toolUseId])
                }
            }
        }
    }

    private suspend fun backfillStep(
        result: RecordEntry.ToolResult,
        use: RecordEntry.ToolUse?,
    ) {
        if (use == null || result.toolUseId in shownTools || result.toolUseId in openTools) return
        val status = if (result.isError) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED
        out(card(use.id, OpenTool(use.name, use.input, null, null), status, result.text))
        remember(shownTools, use.id)
    }

    /** The thread's state for the badge, whether or not a subagent is working. Written only when it changes. */
    suspend fun state(
        state: AgentState,
        detail: String?,
    ) {
        requested = RequestedState(state, detail, yieldsToSubagents = false)
        restate()
    }

    /**
     * The thread's state when the turn is over and nothing waits on you. While a subagent works the thread reads
     * as working instead, so the session does not look finished or waiting on you while work goes on. An approval
     * or a dialog at the desk is set with [state] and shows whatever the subagents do.
     */
    suspend fun turnOver(
        state: AgentState,
        detail: String?,
    ) {
        requested = RequestedState(state, detail, yieldsToSubagents = true)
        restate()
    }

    /** Writes the state again after the subagents changed. Written only when it changes. */
    suspend fun restate() {
        val working = subagents.workingCount
        // A subagent the bridge saw only after a restart, with no turn running, ends in your turn.
        val asked = requested ?: RequestedState(AgentState.WAITING_ON_YOU, YOUR_TURN, true).takeIf { working > 0 }
        asked ?: return
        val next =
            if (asked.yieldsToSubagents && working > 0) {
                AgentState.WORKING to subagentsWorking(working)
            } else {
                asked.state to asked.detail
            }
        if (lastState == next) return
        lastState = next
        out(EventPayload.StatusChanged(threadId = threadId, state = next.first, detail = next.second))
    }

    /**
     * Writes the state and progress again even when unchanged, after something outside the reader overwrote them:
     * a recreated tmux session's reset can land after a hook from the new session.
     */
    suspend fun rewrite(
        approvalOpen: Boolean,
        nowMs: Long,
    ) {
        lastState = null
        lastProgress.clear()
        restate()
        progress(approvalOpen, nowMs)
    }

    /** The progress lines of the pane's thread and of each subagent. Written only when they change. */
    suspend fun progress(
        approvalOpen: Boolean,
        nowMs: Long,
    ) {
        subagentProgress()
        val started = turnStartedAtMs
        val step =
            openTools.entries
                .lastOrNull { it.value.subagentThread == null }
                ?.value
                ?.let { summarise(it.name, it.input, it.agentType) }
        val writing = lastWriteAtMs?.let { nowMs - it < WRITING_MS } == true
        val phase =
            when {
                started == null -> TurnPhase.IDLE
                approvalOpen || status?.status == AgentStatus.WAITING -> TurnPhase.WAITING
                step != null -> TurnPhase.RUNNING_STEP
                writing -> TurnPhase.WRITING
                else -> TurnPhase.WORKING
            }
        val progress =
            EventPayload.TurnProgress(
                threadId = threadId,
                phase = phase,
                currentStep = step.takeIf { started != null },
                startedAtMs = started,
            )
        emit(progress)
    }

    private suspend fun subagentProgress() {
        for (sub in subagents.all) {
            val started = sub.startedAtMs
            val step =
                openTools.values
                    .lastOrNull { it.subagentThread == sub.threadId }
                    ?.let { summarise(it.name, it.input) }
            val phase =
                when {
                    started == null -> TurnPhase.IDLE
                    step != null -> TurnPhase.RUNNING_STEP
                    else -> TurnPhase.WORKING
                }
            emit(EventPayload.TurnProgress(sub.threadId, phase, step.takeIf { started != null }, started))
        }
    }

    private suspend fun emit(progress: EventPayload.TurnProgress) {
        if (lastProgress[progress.threadId] == progress) return
        lastProgress[progress.threadId] = progress
        out(progress)
    }

    private fun card(
        id: String,
        tool: OpenTool,
        status: ToolCallStatus,
        output: String?,
    ) = EventPayload.ToolCall(
        id = id,
        threadId = tool.subagentThread ?: threadId,
        kind = toolKind(tool.name),
        inputSummary = summarise(tool.name, tool.input, tool.agentType),
        output = output,
        status = status,
    )

    private fun agentMessage(
        id: String,
        text: String,
        isStreaming: Boolean,
    ) = EventPayload.Message(
        id = id,
        threadId = threadId,
        role = MessageRole.AGENT,
        // Agents write CommonMark, as in the ACP adapter.
        content = listOf(ContentBlock.Markdown(text)),
        isStreaming = isStreaming,
    )

    private fun remember(
        list: ArrayDeque<String>,
        value: String,
    ) {
        list.addLast(value)
        while (list.size > REMEMBERED) list.removeFirst()
    }

    companion object {
        /** How many left agent sessions a pane remembers. A late hook comes from the one just left. */
        private const val MAX_RETIRED = 8

        private const val FILL_PREFIX = "claude:fill:"

        // Bytes of the note digest kept in an id: 64 bits, plenty for the notes of one session.
        private const val DIGEST_BYTES = 8
        private val AGENT_TOOLS = setOf("Agent", "Task")

        /** The detail of a thread whose turn is over and waits for your next prompt. */
        const val YOUR_TURN = "Your turn"

        /** The detail of a thread that reads as working because [count] of its subagents are. */
        fun subagentsWorking(count: Int): String = if (count == 1) "1 subagent working" else "$count subagents working"

        /** A batch this recent counts as the agent writing. */
        const val WRITING_MS = 2_000L
        private const val REMEMBERED = 200

        /** Texts compare equal when they differ only in surrounding or repeated whitespace. */
        fun normalize(text: String): String = text.trim().replace(Regex("\\s+"), " ")

        /** The output of a finished step, from its hook event. */
        fun outputOf(
            name: String,
            event: JsonObject,
            failed: Boolean,
        ): String? =
            if (failed) {
                event.str("error")?.take(TOOL_OUTPUT_CHARS)
            } else {
                describeResult(name, event["tool_response"] as JsonElement?)
            }
    }
}
