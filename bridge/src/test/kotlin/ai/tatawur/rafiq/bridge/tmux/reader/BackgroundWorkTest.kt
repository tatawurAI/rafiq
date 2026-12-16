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
            assertTrue(refused.message.orEmpty().contains("A turn started"), refused.message)
            assertTrue(io.enters.isEmpty(), "Enter is not pressed into a running turn")
        }

    @Test
    fun a_turn_that_shows_on_screen_while_the_paste_settles_gets_no_enter() =
        runTest {
            val reader = turnEndedWithBackgroundWork()
            // The turn's hook has not arrived yet, but the screen already shows it.
            io.onPaste = { io.screen = ClaudeScreens.runningWithDraft("hello") }

            val refused = assertFailsWith<SessionException.Conflict> { reader.prompt(SESSION, "hello", "c-3") }

            assertEquals(SendRefusal.STATE_UNKNOWN, refused.code)
            assertTrue(refused.message.orEmpty().contains("A turn started"), refused.message)
            assertTrue(io.enters.isEmpty(), "Enter is not pressed into a running turn")
        }

    /** A reader in a turn the hooks opened, while the status says `busy` and the pane shows [screen]. */
    private suspend fun TestScope.inTurn(
        screen: String,
        log: FakeReaderLog = this@BackgroundWorkTest.log,
    ): ClaudeReader {
        val reader = reader(log, io = io, statuses = statuses)
        reader.onEvent(hook(event("SessionStart", "source" to "startup")))
        settle(10)
        turnStarts(reader)
        statuses.status = AgentStatus.BUSY
        io.screen = screen
        return reader
    }

    private fun FakeReaderLog.lastState() = all<EventPayload.StatusChanged>().last()

    private val stopped = EventPayload.StatusChanged("main", AgentState.WAITING_ON_YOU, "Stopped.")

    @Test
    fun an_esc_at_the_desk_during_background_work_ends_the_turn() =
        runTest {
            inTurn(ClaudeScreens.RUNNING)
            settle(10_000)
            assertEquals(AgentState.WORKING, log.lastState().state, "a turn that runs stays open")

            io.screen = ClaudeScreens.INTERRUPTED_WITH_BACKGROUND_SHELL
            settle(10_000)

            assertEquals(stopped, log.lastState())
        }

    @Test
    fun a_screen_that_shows_a_turn_running_or_is_unclear_never_ends_the_turn() =
        runTest {
            val screens =
                listOf(
                    ClaudeScreens.RUNNING,
                    ClaudeScreens.RUNNING_SPINNER_ONLY,
                    ClaudeScreens.RUNNING_HINT_ONLY,
                    ClaudeScreens.NO_FOOTER,
                    ClaudeScreens.ONE_RULE,
                    ClaudeScreens.DIALOG,
                    ClaudeScreens.HINT_IN_SPINNER,
                    ClaudeScreens.TEAMMATE_MENTIONS_SHELLS,
                    // No sign of a turn, but no count of background work either: not enough to end a turn.
                    ClaudeScreens.IDLE,
                )
            for (screen in screens) {
                val each = FakeReaderLog()
                inTurn(screen, each)
                settle(60_000)
                assertEquals(AgentState.WORKING, each.lastState().state, screen)
            }
        }

    @Test
    fun one_frame_without_a_turn_between_frames_with_one_does_not_end_the_turn() =
        runTest {
            inTurn(ClaudeScreens.RUNNING)
            // Each status poll reads the pane once. Every other read catches a frame with no sign of the turn.
            statuses.onCall = { poll ->
                io.screen = if (poll % 2 == 0) ClaudeScreens.BACKGROUND_SHELL else ClaudeScreens.RUNNING
            }
            settle(60_000)

            assertEquals(AgentState.WORKING, log.lastState().state)
        }

    @Test
    fun a_turn_the_hooks_missed_holds_a_prompt_back_and_shows_working() =
        runTest {
            // The turn started while the bridge was down, so no hook opened it.
            val reader = reader(log, io = io, statuses = statuses)
            reader.onEvent(hook(event("SessionStart", "source" to "startup")))
            settle(10)
            statuses.status = AgentStatus.BUSY
            io.screen = ClaudeScreens.RUNNING

            reader.prompt(SESSION, "and then deploy", "c-1")
            settle(5_000)
            assertTrue(io.pasted.isEmpty(), "nothing is typed into a running turn")
            assertEquals(EventPayload.StatusChanged("main", AgentState.WORKING, "Working"), log.lastState())

            io.screen = ClaudeScreens.BACKGROUND_SHELL
            reader.onEvent(hook(event("Stop")))
            settle(500)
            assertEquals(listOf("and then deploy"), io.pasted)
        }
}
