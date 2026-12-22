package ai.tatawur.rafiq.protocol

import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class EventSerializationTest {
    private fun event(payload: EventPayload) =
        Event(sessionId = "s-1", seq = 7, timestampMs = 1_767_225_600_000, payload = payload)

    private fun decode(json: String): Event = protocolJson.decodeFromString(Event.serializer(), json)

    private fun encode(event: Event): String = protocolJson.encodeToString(Event.serializer(), event)

    @Test
    fun message_event_has_the_documented_wire_shape() {
        val event =
            event(
                EventPayload.Message(
                    id = "m-1",
                    threadId = "t-1",
                    role = MessageRole.AGENT,
                    content = listOf(ContentBlock.Text("Tests pass."), ContentBlock.Markdown("**Done**")),
                    isStreaming = true,
                ),
            )

        val expected =
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"message","id":"m-1",""" +
                """"thread_id":"t-1","role":"agent","content":[{"type":"text","text":"Tests pass."},""" +
                """{"type":"markdown","markdown":"**Done**"}],"streaming":true}}"""
        assertEquals(expected, encode(event))
    }

    @Test
    fun a_device_code_sign_in_and_its_clearing_have_the_documented_wire_shape() {
        val required =
            EventPayload.AuthRequired(
                id = "au-1",
                provider = "Example",
                kind = AuthKind.DEVICE_CODE,
                url = "https://login.example.com/device",
                code = "ABCD-1234",
            )

        assertEquals(
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"auth_required","id":"au-1",""" +
                """"provider":"Example","kind":"device_code","url":"https://login.example.com/device",""" +
                """"code":"ABCD-1234"}}""",
            encode(event(required)),
        )
        assertEquals(
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"auth_resolved","id":"au-1",""" +
                """"outcome":"completed"}}""",
            encode(event(EventPayload.AuthResolved(id = "au-1", outcome = AuthOutcome.COMPLETED))),
        )
        // A newer bridge may add outcomes. They read as unknown, and the card still goes away.
        val newer =
            decode(
                """{"session_id":"s-1","seq":8,"ts_ms":0,"payload":{"type":"auth_resolved","id":"au-1",""" +
                    """"outcome":"relayed"}}""",
            )
        assertEquals(EventPayload.AuthResolved("au-1", AuthOutcome.UNKNOWN), newer.payload)
    }

    @Test
    fun a_redirect_sign_in_carries_its_callback_port_and_a_preview_end_has_the_documented_wire_shape() {
        val required =
            EventPayload.AuthRequired(
                id = "au-2",
                provider = "example-provider",
                kind = AuthKind.REDIRECT,
                url = "https://login.example.com/authorize",
                expiresAtMs = 1_767_226_200_000,
                callbackPort = 53682,
            )

        assertEquals(
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"auth_required","id":"au-2",""" +
                """"provider":"example-provider","kind":"redirect","url":"https://login.example.com/authorize",""" +
                """"expires_at_ms":1767226200000,"callback_port":53682}}""",
            encode(event(required)),
        )
        assertEquals(
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"preview_ended","id":"p-1"}}""",
            encode(event(EventPayload.PreviewEnded(id = "p-1"))),
        )
    }

    @Test
    fun a_ports_change_has_the_documented_wire_shape() {
        val ports =
            EventPayload.SessionPortsChanged(
                listOf(OpenPort(5173, "node on port 5173", previewId = "p-1"), OpenPort(8000, "python3 on port 8000")),
            )

        assertEquals(
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"session_ports_changed",""" +
                """"ports":[{"port":5173,"label":"node on port 5173","preview_id":"p-1"},""" +
                """{"port":8000,"label":"python3 on port 8000"}]}}""",
            encode(event(ports)),
        )
    }

    // A released app that predates the kind must keep the event, its seq and its bytes, and show it as plain text.
    @Test
    fun a_ports_change_decodes_as_unknown_in_a_build_without_the_kind() {
        val json =
            """{"session_id":"s-1","seq":9,"ts_ms":0,"payload":{"type":"session_ports_changed",""" +
                """"ports":[{"port":5173,"label":"node on port 5173"}]}}"""
        val older = protocolJson.decodeFromString(OlderEvent.serializer(), json)

        assertEquals(9, older.seq)
        assertEquals("session_ports_changed", (older.payload as OlderPayload.Unknown).type)
        assertEquals(json, protocolJson.encodeToString(OlderEvent.serializer(), older))
        // The older model still reads the kinds it knows, so the line above is not true of everything.
        val ended = """{"session_id":"s-1","seq":10,"ts_ms":0,"payload":{"type":"preview_ended","id":"p-1"}}"""
        assertEquals(
            OlderPayload.PreviewEnded("p-1"),
            protocolJson.decodeFromString(OlderEvent.serializer(), ended).payload,
        )
    }

    // The app folds a thread's earlier conversation on this kind, so its wire shape is pinned.
    @Test
    fun a_new_conversation_has_the_documented_wire_shape_and_an_unknown_reason_still_decodes() {
        val started = EventPayload.ConversationStarted(threadId = "main", reason = ConversationStartReason.CLEAR)
        val json =
            """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,""" +
                """"payload":{"type":"conversation_started","thread_id":"main","reason":"clear"}}"""

        assertEquals(json, encode(event(started)))
        assertEquals(
            EventPayload.ConversationStarted("main", ConversationStartReason.UNKNOWN),
            decode(json.replace("\"clear\"", "\"rewind\"")).payload,
        )
    }

    @Test
    fun a_sign_in_from_an_older_bridge_has_no_callback_port() {
        val older =
            decode(
                """{"session_id":"s-1","seq":8,"ts_ms":0,"payload":{"type":"auth_required","id":"au-1",""" +
                    """"provider":"Example","kind":"redirect","url":"https://login.example.com/authorize"}}""",
            )

        assertEquals(null, (older.payload as EventPayload.AuthRequired).callbackPort)
    }

    private val session =
        Session(
            id = "s-1",
            agent = "example-agent",
            projectPath = "/srv/projects/weather-app",
            title = "Add hourly forecast",
            status = AgentState.WORKING,
            createdAtMs = 1_767_225_000_000,
            updatedAtMs = 1_767_225_600_000,
        )

    // One payload of every kind, with every optional field set.
    private val oneOfEachKind =
        listOf(
            EventPayload.SessionUpdated(session),
            EventPayload.ThreadUpdated(
                AgentThread(
                    id = "t-2",
                    sessionId = "s-1",
                    parentThreadId = "t-1",
                    kind = ThreadKind.SUBAGENT,
                    title = "Search the API docs",
                    status = AgentState.DONE,
                ),
            ),
            EventPayload.Message(
                id = "m-1",
                threadId = "t-1",
                role = MessageRole.USER,
                content = listOf(ContentBlock.Image("data:image/png;base64,AAAA", "image/png", "A chart")),
            ),
            EventPayload.MessageDelta(messageId = "m-1", threadId = "t-1", text = " more"),
            EventPayload.ToolCall(
                id = "c-1",
                threadId = "t-1",
                kind = ToolCallKind.EDIT,
                inputSummary = "Edit src/forecast.kt",
                output = "1 file changed",
                status = ToolCallStatus.COMPLETED,
            ),
            EventPayload.ApprovalRequest(
                id = "a-1",
                toolCallId = "c-2",
                description = "Run the test suite",
                options =
                    listOf(
                        ApprovalOption("o-1", ApprovalOptionKind.ALLOW_ONCE, "Allow once"),
                        ApprovalOption("o-2", ApprovalOptionKind.ALLOW_ALWAYS, "Always allow"),
                        ApprovalOption("o-3", ApprovalOptionKind.DENY, "Deny"),
                    ),
                expiresAtMs = 1_767_225_900_000,
                detail = ApprovalDetail("npm test\nnpm run lint", lineCount = 2, sessionRule = "Bash(npm test:*)"),
            ),
            EventPayload.ApprovalResolved(id = "a-1", outcome = ApprovalOutcome.SELECTED, optionId = "o-1"),
            EventPayload.StatusChanged(
                threadId = "t-1",
                state = AgentState.WAITING_ON_YOU,
                detail = "Needs approval",
            ),
            EventPayload.AuthRequired(
                id = "au-1",
                provider = "example-provider",
                kind = AuthKind.DEVICE_CODE,
                url = "https://example.com/device",
                code = "ABCD-1234",
            ),
            EventPayload.AuthResolved(id = "au-1", outcome = AuthOutcome.SUPERSEDED),
            EventPayload.PreviewAvailable(
                id = "p-1",
                url = "https://server.example.ts.net:3000",
                label = "docs-site",
                port = 3000,
            ),
            EventPayload.PreviewEnded(id = "p-1"),
            EventPayload.SessionPortsChanged(
                listOf(OpenPort(5173, "node on port 5173", previewId = "p-2"), OpenPort(8000, "python3 on port 8000")),
            ),
            EventPayload.FileChanged(
                path = "src/forecast.kt",
                changeType = FileChangeKind.MODIFIED,
                diffRef = "d-1",
                gitStatus = " M",
            ),
            EventPayload.TurnProgress(
                threadId = "t-1",
                phase = TurnPhase.RUNNING_STEP,
                currentStep = "Bash: npm test",
                startedAtMs = 1_767_225_600_000,
            ),
            EventPayload.PromptDelivery(
                clientId = "c-9",
                threadId = "t-1",
                state = DeliveryState.NOT_DELIVERED,
                code = "input_not_empty",
                message = "There is half-typed text in the terminal.",
            ),
            EventPayload.ChatIncomplete(threadId = "t-1", reason = "reply_mismatch"),
            EventPayload.ConversationStarted(threadId = "t-1", reason = ConversationStartReason.CLEAR),
        )

    // A kind missing from the known set, or a changed wire name, would decode to Unknown here
    // and fail the comparison.
    @Test
    fun every_payload_kind_survives_a_round_trip() {
        for (payload in oneOfEachKind) {
            val original = event(payload)
            assertEquals(original, decode(encode(original)), "round trip of ${payload::class.simpleName}")
        }
    }

    // Keeps the round-trip list complete: adding a payload kind without a sample fails here.
    @Test
    fun round_trip_samples_cover_every_known_payload_kind() {
        val knownTypes =
            EventPayload.Known
                .serializer()
                .descriptor
                .getElementDescriptor(1)
                .elementNames
                .toSet()
        val sampledTypes =
            oneOfEachKind
                .map { protocolJson.encodeToJsonElement(EventPayloadSerializer, it).jsonObject.getValue("type") }
                .map { it.jsonPrimitive.content }
                .toSet()

        assertEquals(knownTypes, sampledTypes)
    }

    @Test
    fun unknown_payload_type_decodes_to_unknown_and_re_encodes_unchanged() {
        val json = """{"session_id":"s-1","seq":7,"ts_ms":1767225600000,"payload":{"type":"plan_updated","steps":3}}"""

        val event = decode(json)

        assertEquals("plan_updated", (event.payload as EventPayload.Unknown).type)
        assertEquals(json, encode(event))
    }

    // A peer on another protocol version may send a known type without a field this build
    // requires. Only that payload degrades; the event, its seq and the raw fields survive.
    @Test
    fun known_payload_type_with_a_missing_field_decodes_to_unknown_and_re_encodes_unchanged() {
        val json =
            """{"session_id":"s-1","seq":8,"ts_ms":1767225600000,""" +
                """"payload":{"type":"message_delta","message_id":"m-1"}}"""

        val event = decode(json)

        assertEquals(8, event.seq)
        assertEquals("message_delta", (event.payload as EventPayload.Unknown).type)
        assertEquals(json, encode(event))
    }

    @Test
    fun unknown_content_block_type_decodes_to_unknown() {
        val json =
            """{"session_id":"s-1","seq":1,"ts_ms":0,"payload":{"type":"message","id":"m-1","thread_id":"t-1",""" +
                """"content":[{"type":"audio","uri":"a.ogg"}]}}"""

        val message = decode(json).payload as EventPayload.Message

        val raw = JsonObject(mapOf("type" to JsonPrimitive("audio"), "uri" to JsonPrimitive("a.ogg")))
        assertEquals(listOf(ContentBlock.Unknown(raw)), message.content)
    }

    @Test
    fun a_newer_peer_adding_fields_and_enum_values_still_decodes() {
        val extraField =
            """{"session_id":"s-1","seq":2,"ts_ms":0,"origin":"elsewhere",""" +
                """"payload":{"type":"message_delta","message_id":"m-1","thread_id":"t-1","text":"hi","tokens":1}}"""
        val newEnumValue =
            """{"session_id":"s-1","seq":3,"ts_ms":0,""" +
                """"payload":{"type":"status_changed","state":"sleeping"}}"""

        assertEquals(EventPayload.MessageDelta("m-1", "t-1", "hi"), decode(extraField).payload)
        assertEquals(EventPayload.StatusChanged(state = AgentState.UNKNOWN), decode(newEnumValue).payload)
    }
}
