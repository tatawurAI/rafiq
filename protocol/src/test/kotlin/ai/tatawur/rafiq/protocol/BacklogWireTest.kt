package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.SessionBacklog
import kotlin.test.Test
import kotlin.test.assertEquals

/** The body of `GET /sessions/{id}/events` (ADR 0020), which the app reads when you open a session. */
class BacklogWireTest {
    @Test
    fun a_backlog_has_the_documented_wire_shape() {
        val event = Event("ses_weather", 7, 1_767_225_600_000, EventPayload.StatusChanged("main", AgentState.DONE))
        val json =
            """{"events":[{"session_id":"ses_weather","seq":7,"ts_ms":1767225600000,""" +
                """"payload":{"type":"status_changed","thread_id":"main","state":"done"}}],"last_seq":7,"more":true}"""

        assertEquals(
            json,
            protocolJson.encodeToString(SessionBacklog.serializer(), SessionBacklog(listOf(event), 7, true)),
        )
        assertEquals(
            SessionBacklog(listOf(event), 7, true),
            protocolJson.decodeFromString(SessionBacklog.serializer(), json),
        )
    }
}
