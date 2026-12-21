package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A pane that moves on to a new Claude Code conversation tells the app with one `conversation_started`, so the
 * phone folds the old chat away instead of running the two together.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMarkerTest {
    private val log = FakeReaderLog()
    private val first = "00000000-0000-4000-8000-000000000001"
    private val second = "00000000-0000-4000-8000-000000000002"

    private fun TestScope.settle() {
        advanceTimeBy(5_000)
        runCurrent()
    }

    private fun markers() = log.all<EventPayload.ConversationStarted>()

    /** A turn of the conversation [sessionId] that is already running when the bridge first hears of the pane. */
    private suspend fun TestScope.turnIn(
        reader: ClaudeReader,
        sessionId: String,
    ) {
        reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "map the repo", sessionId = sessionId)))
        reader.onEvent(
            hook(event("SubagentStart", "agent_id" to "a1", "agent_type" to "Explore", sessionId = sessionId)),
        )
        reader.onEvent(hook(display("Looking.", sessionId = sessionId)))
        reader.onEvent(hook(event("Stop", "last_assistant_message" to "Looking.", sessionId = sessionId)))
        settle()
    }

    private fun display(
        text: String,
        sessionId: String,
    ) = event(
        "MessageDisplay",
        "message_id" to "m1",
        "index" to 0,
        "final" to true,
        "delta" to text,
        sessionId = sessionId,
    )

    @Test
    fun clear_marks_a_new_conversation_once_after_the_old_subagents_are_settled() =
        runTest {
            val reader = reader(log)
            turnIn(reader, first)

            reader.onEvent(hook(event("SessionEnd", "reason" to "clear", sessionId = first)))
            reader.onEvent(hook(event("SessionStart", "source" to "clear", sessionId = second)))
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "start over", sessionId = second)))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR)), markers())
            val marker = log.events.indexOf(markers().single())
            val subagentDone =
                log.events.indexOfLast {
                    it is EventPayload.ThreadUpdated && it.thread.id == "sub-a1" && it.thread.status == AgentState.DONE
                }
            assertTrue(subagentDone in 0 until marker, "the old subagent settles before the marker")
        }

    @Test
    fun a_pane_first_heard_of_mid_conversation_gets_no_marker() =
        runTest {
            val reader = reader(log)

            turnIn(reader, first)

            assertEquals(emptyList(), markers())
        }

    @Test
    fun a_fresh_claude_in_the_same_pane_after_the_last_one_exited_marks_a_new_conversation() =
        runTest {
            val reader = reader(log)
            turnIn(reader, first)
            reader.onEvent(hook(event("SessionEnd", "reason" to "prompt_input_exit", sessionId = first)))
            settle()

            reader.onEvent(hook(event("SessionStart", "source" to "startup", sessionId = second), pid = PID + 1))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP)), markers())
        }

    // After a restart the bridge does not know the pane's last conversation, but a start hook says one begins now.
    @Test
    fun after_a_bridge_restart_a_conversation_that_starts_in_the_pane_is_still_marked() =
        runTest {
            val reader = reader(log)

            reader.onEvent(hook(event("SessionStart", "source" to "resume", sessionId = second)))
            reader.onEvent(hook(event("SessionStart", "source" to "compact", sessionId = first)))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.RESUME)), markers())
        }
}
