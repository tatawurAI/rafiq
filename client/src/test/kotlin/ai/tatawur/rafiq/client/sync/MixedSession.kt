package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.protocol.TurnPhase
import ai.tatawur.rafiq.protocol.protocolJson

/**
 * A short session with every kind of event the reducer keeps state for, so a fold cut at any `seq` has something in
 * flight: a streamed message, a step that is updated later, an approval and a sign-in that end in a later
 * conversation, previews, ports, prompt deliveries, a subagent of an earlier conversation, an event kind this build
 * does not know, and three conversations on the main thread.
 */
internal object MixedSession {
    const val SESSION_ID = "ses_mixed"
    private const val START_MS = 1_765_584_000_000L

    fun events(): List<Event> {
        val main = AgentThread("main", SESSION_ID, null, ThreadKind.MAIN, "main", AgentState.WORKING)
        val sub = AgentThread("sub:1", SESSION_ID, "main", ThreadKind.SUBAGENT, "Explore", AgentState.WORKING)
        val payloads =
            listOf(
                EventPayload.SessionUpdated(
                    Session(SESSION_ID, "claude-code", "/work/weather-app", "weather-app", AgentState.WORKING, 1, 1),
                ),
                EventPayload.ThreadUpdated(main),
                EventPayload.PromptDelivery("prompt:1", "main", DeliveryState.QUEUED),
                message("user:1", MessageRole.USER, "Make the forecast faster."),
                EventPayload.PromptDelivery("prompt:1", "main", DeliveryState.DELIVERED),
                EventPayload.TurnProgress("main", TurnPhase.WORKING, startedAtMs = START_MS),
                EventPayload.Message("agent:1", "main", MessageRole.AGENT, listOf(ContentBlock.Text("Look")), true),
                EventPayload.MessageDelta("agent:1", "main", "ing at "),
                EventPayload.MessageDelta("agent:1", "main", "the cache."),
                tool("tool:1", ToolCallStatus.IN_PROGRESS),
                EventPayload.TurnProgress("main", TurnPhase.RUNNING_STEP, currentStep = "Read cache.kt"),
                tool("tool:1", ToolCallStatus.COMPLETED, output = "fun cache() = Unit"),
                EventPayload.ThreadUpdated(sub),
                EventPayload.ToolCall("tool:sub", "sub:1", ToolCallKind.SEARCH, "Search forecasts"),
                EventPayload.SessionPortsChanged(listOf(OpenPort(5173, "node - weather-app - 5173"))),
                EventPayload.PreviewAvailable("preview:1", "https://preview.example.ts.net/1", "vite", 5173),
                tool("tool:2", ToolCallStatus.PENDING),
                EventPayload.ApprovalRequest(
                    "approval:2",
                    "tool:2",
                    "Run the tests",
                    listOf(ApprovalOption("yes", ApprovalOptionKind.ALLOW_ONCE, "Yes")),
                ),
                EventPayload.AuthRequired(
                    "auth:1",
                    "github",
                    AuthKind.DEVICE_CODE,
                    "https://github.com/login",
                    "AB-12",
                ),
                EventPayload.FileChanged("src/cache.kt", FileChangeKind.MODIFIED),
                EventPayload.ChatIncomplete("main", "reader_gap"),
                unknown(),
                EventPayload.ThreadUpdated(sub.copy(status = AgentState.DONE)),
                EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR),
                message("user:2", MessageRole.USER, "Now the radar."),
                EventPayload.ApprovalResolved("approval:2", ApprovalOutcome.SELECTED, "yes"),
                tool("tool:2", ToolCallStatus.COMPLETED, output = "12 passed"),
                EventPayload.AuthResolved("auth:1", AuthOutcome.COMPLETED),
                EventPayload.PreviewEnded("preview:1"),
                EventPayload.PromptDelivery("prompt:2", "main", DeliveryState.NOT_DELIVERED, "busy"),
                message("agent:2", MessageRole.AGENT, "The radar loads in half the time."),
                EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR),
                EventPayload.SessionPortsChanged(emptyList()),
                message("user:3", MessageRole.USER, "Thanks."),
                EventPayload.TurnProgress("main", TurnPhase.IDLE),
                EventPayload.StatusChanged("main", AgentState.DONE),
            )
        return payloads.mapIndexed { i, payload -> Event(SESSION_ID, i + 1L, START_MS + i, payload) }
    }

    private fun message(
        id: String,
        role: MessageRole,
        text: String,
    ) = EventPayload.Message(id, "main", role, listOf(ContentBlock.Markdown(text)))

    private fun tool(
        id: String,
        status: ToolCallStatus,
        output: String? = null,
    ) = EventPayload.ToolCall(id, "main", ToolCallKind.COMMAND, "Run $id", output, status)

    private fun unknown(): EventPayload =
        protocolJson.decodeFromString(EventPayload.serializer(), """{"type":"weather_report","sky":"clear"}""")
}
