package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.protocol.TurnPhase

/**
 * A long tmux-style session, as a pane that ran for a week writes it: [conversations] conversations split by
 * `conversation_started` on the main thread, each turn a prompt, working status, tool calls with long output (a call
 * in progress, a progress line and the finished call), a subagent now and then, and a reply. About [events] events.
 *
 * The first conversation also opens a port and asks an approval that nobody answers, so both stay live across every
 * new conversation.
 *
 * Every tool output is the same string, so the test itself stays small while the fold counts its characters.
 */
internal object LongSession {
    const val SESSION_ID = "ses_long"
    const val OUTPUT_CHARS = 4_000
    const val PORT = 5173
    const val APPROVAL_TOOL = "tool:deploy"
    private const val START_MS = 1_765_584_000_000L
    private const val TOOLS_PER_TURN = 4
    private const val SUBAGENT_EVERY = 12
    private const val SUBAGENT_TOOLS = 3
    private val output = "x".repeat(OUTPUT_CHARS)

    /** The `seq` of each `conversation_started` in [events], oldest first. */
    fun markers(events: List<Event>): List<Long> =
        events.filter { it.payload is EventPayload.ConversationStarted }.map { it.seq }

    fun events(
        events: Int,
        conversations: Int = 21,
    ): List<Event> {
        val payloads = mutableListOf<EventPayload>()
        val session = Session(SESSION_ID, "claude-code", "/work/weather-app", "weather-app", AgentState.DONE, 1, 1)
        payloads += EventPayload.SessionUpdated(session)
        payloads += EventPayload.ThreadUpdated(AgentThread("main", SESSION_ID, null, ThreadKind.MAIN, "main"))
        payloads += EventPayload.SessionPortsChanged(listOf(OpenPort(PORT, "node - weather-app - $PORT")))
        payloads +=
            EventPayload.ToolCall(
                APPROVAL_TOOL,
                "main",
                ToolCallKind.COMMAND,
                "Deploy",
                status = ToolCallStatus.PENDING,
            )
        payloads +=
            EventPayload.ApprovalRequest(
                "approval:deploy",
                APPROVAL_TOOL,
                "Deploy weather-app",
                listOf(ApprovalOption("yes", ApprovalOptionKind.ALLOW_ONCE, "Yes")),
            )
        val perConversation = events / conversations
        var conversation = 0
        var turn = 0
        while (payloads.size < events) {
            if (payloads.size >= (conversation + 1) * perConversation && conversation < conversations - 1) {
                conversation++
                payloads += EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR)
            }
            payloads += turn(turn)
            turn++
        }
        return payloads.mapIndexed { i, payload -> Event(SESSION_ID, i + 1L, START_MS + i, payload) }
    }

    private fun turn(turn: Int): List<EventPayload> {
        val payloads = mutableListOf<EventPayload>()
        payloads += message("user:$turn", "main", MessageRole.USER, "Make step $turn faster.")
        payloads += EventPayload.StatusChanged("main", AgentState.WORKING)
        payloads += EventPayload.TurnProgress("main", TurnPhase.WORKING)
        repeat(TOOLS_PER_TURN) { payloads += tool("main", "tool:$turn:$it") }
        if (turn % SUBAGENT_EVERY == SUBAGENT_EVERY - 1) {
            val thread = "sub:$turn"
            val sub = AgentThread(thread, SESSION_ID, "main", ThreadKind.SUBAGENT, thread, AgentState.WORKING)
            payloads += EventPayload.ThreadUpdated(sub)
            repeat(SUBAGENT_TOOLS) { payloads += tool(thread, "tool:$thread:$it") }
            payloads += message("agent:$thread", thread, MessageRole.AGENT, "Looked into step $turn.")
            payloads += EventPayload.ThreadUpdated(sub.copy(status = AgentState.DONE))
        }
        payloads += message("agent:$turn", "main", MessageRole.AGENT, "Step $turn is faster now.")
        payloads += EventPayload.TurnProgress("main", TurnPhase.IDLE)
        payloads += EventPayload.StatusChanged("main", AgentState.DONE)
        return payloads
    }

    private fun tool(
        threadId: String,
        id: String,
    ): List<EventPayload> =
        listOf(
            EventPayload.ToolCall(id, threadId, ToolCallKind.READ, "Read $id", status = ToolCallStatus.IN_PROGRESS),
            EventPayload.TurnProgress(threadId, TurnPhase.RUNNING_STEP, currentStep = "Read $id"),
            EventPayload.ToolCall(id, threadId, ToolCallKind.READ, "Read $id", output, ToolCallStatus.COMPLETED),
        )

    private fun message(
        id: String,
        threadId: String,
        role: MessageRole,
        text: String,
    ) = EventPayload.Message(id, threadId, role, listOf(ContentBlock.Markdown(text)))
}
