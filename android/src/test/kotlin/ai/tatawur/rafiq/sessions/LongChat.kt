package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus

/**
 * One long conversation in tmux, as a long Claude Code turn writes it: a prompt, steps that start and finish, and a
 * reply, again and again. It ends with a reply still streaming, which [token] adds to.
 */
internal object LongChat {
    const val SESSION_ID = "s-1"
    const val MAIN = "main"
    const val STREAMING = "agent:streaming"
    private const val STEPS_PER_TURN = 4

    /** About [events] events of the conversation. */
    fun events(events: Int): List<Event> {
        val payloads = mutableListOf<EventPayload>()
        val session =
            Session(
                SESSION_ID,
                "claude-code",
                "/work/weather-app",
                "weather-app",
                AgentState.WORKING,
                1,
                1,
                terminal = true,
            )
        payloads += EventPayload.SessionUpdated(session)
        payloads += EventPayload.ThreadUpdated(AgentThread(MAIN, SESSION_ID, null, ThreadKind.MAIN, "main"))
        var turn = 0
        while (payloads.size < events) {
            payloads += message("user:$turn", MessageRole.USER, "Make step $turn faster.")
            repeat(STEPS_PER_TURN) {
                val id = "tool:$turn:$it"
                payloads +=
                    EventPayload.ToolCall(id, MAIN, ToolCallKind.READ, "Read $id", status = ToolCallStatus.IN_PROGRESS)
                payloads +=
                    EventPayload.ToolCall(id, MAIN, ToolCallKind.READ, "Read $id", "done", ToolCallStatus.COMPLETED)
            }
            payloads += message("agent:$turn", MessageRole.AGENT, "Step $turn is faster now.")
            turn++
        }
        payloads += message(STREAMING, MessageRole.AGENT, "Working on it", streaming = true)
        return payloads.mapIndexed { i, payload -> Event(SESSION_ID, i + 1L, i.toLong(), payload) }
    }

    /** The next streamed token of the reply after [state]. */
    fun token(state: SessionScreenState): Event =
        Event(SESSION_ID, state.lastSeq + 1, 0, EventPayload.MessageDelta(STREAMING, MAIN, "x"))

    private fun message(
        id: String,
        role: MessageRole,
        text: String,
        streaming: Boolean = false,
    ) = EventPayload.Message(id, MAIN, role, listOf(ContentBlock.Markdown(text)), streaming)
}
