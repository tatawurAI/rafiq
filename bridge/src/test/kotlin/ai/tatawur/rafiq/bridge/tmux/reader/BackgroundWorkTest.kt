package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SendRefusal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Claude Code reports `busy` while a background command, monitor or subagent runs, also after its turn ended with
 * `Stop` and its input box waits for you (ADR 0018). Only a turn the hooks opened holds a prompt back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundWorkTest {
    private val log = FakeReaderLog()
    private val io = FakePaneIo()
    private val statuses = FakeStatuses()

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun deliveries() = log.all<EventPayload.PromptDelivery>().map { it.state to it.code }

    /** A reader whose turn ended with `Stop` while background work keeps the agent `busy`. */
    private suspend fun TestScope.turnEndedWithBackgroundWork(queued: String? = null): ClaudeReader {
        val reader = reader(log, io = io, statuses = statuses)
        reader.onEvent(hook(event("SessionStart", "source" to "startup")))
        settle(10)
        turnStarts(reader)
        statuses.status = AgentStatus.BUSY
        if (queued != null) reader.prompt(SESSION, queued, "c-1")
        reader.onEvent(hook(event("Stop")))
        runCurrent()
        return reader
    }

    @Test
    fun a_queued_prompt_is_typed_once_the_turn_ends_although_background_work_keeps_claude_busy() =
        runTest {
            val reader = turnEndedWithBackgroundWork(queued = "and then deploy")
            settle(500)
            assertEquals(listOf("and then deploy"), io.pasted)
            assertEquals(listOf(PANE), io.enters)

            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "and then deploy", "prompt_id" to "p-1")))
            settle(1_000)

            assertEquals(listOf(DeliveryState.QUEUED to null, DeliveryState.DELIVERED to null), deliveries())
        }

    @Test
    fun a_prompt_sent_during_background_work_goes_straight_out() =
        runTest {
            val reader = turnEndedWithBackgroundWork()

            reader.prompt(SESSION, "how is the deploy?", "c-2")

            assertEquals(listOf("how is the deploy?"), io.pasted)
            assertEquals(listOf(PANE), io.enters)
            assertTrue(deliveries().none { it.first == DeliveryState.QUEUED }, "nothing waits in the bridge")
        }

    @Test
    fun chat_shows_your_turn_not_working_while_only_background_work_runs() =
        runTest {
            // The queued prompt keeps the status poll going, as it did when Chat showed "Working".
            turnEndedWithBackgroundWork(queued = "and then deploy")
            settle(4_000)

            assertEquals(
                EventPayload.StatusChanged("main", AgentState.WAITING_ON_YOU, PaneConversation.YOUR_TURN),
                log.all<EventPayload.StatusChanged>().last(),
            )
        }

    @Test
    fun a_turn_that_starts_while_the_paste_settles_gets_no_enter() =
        runTest {
            val reader = turnEndedWithBackgroundWork()
            // The background work's notice starts a turn right as the bridge types.
            val notice = hook(event("UserPromptSubmit", "prompt" to "<task-notification>"))
            io.onPaste = { backgroundScope.launch { reader.onEvent(notice) } }

            val refused = assertFailsWith<SessionException.Conflict> { reader.prompt(SESSION, "hello", "c-3") }

            assertEquals(SendRefusal.STATE_UNKNOWN, refused.code)
            assertTrue(io.enters.isEmpty(), "Enter is not pressed into a running turn")
        }
}
