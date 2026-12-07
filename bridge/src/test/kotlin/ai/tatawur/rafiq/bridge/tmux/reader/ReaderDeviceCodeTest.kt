package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A device code a shell command prints in a Claude Code pane becomes one card, which goes with the command. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderDeviceCodeTest {
    private val log = FakeReaderLog()
    private val io = FakePaneIo()

    private fun TestScope.settle(ms: Long = 5_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private suspend fun TestScope.signInRunning(reader: ClaudeReader) {
        reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "sign in to GitHub")))
        reader.onEvent(hook(bashStep("PreToolUse", "toolu_1", "gh auth login --web")))
        io.screen = SIGNING_IN
        // Several status polls read the pane while the command waits for you.
        settle()
    }

    @Test
    fun a_code_shown_while_the_command_runs_is_one_card_that_goes_when_the_command_finishes() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            signInRunning(reader)

            val card = log.all<EventPayload.AuthRequired>().single()
            assertEquals("GitHub", card.provider)
            assertEquals("https://github.com/login/device", card.url)
            assertEquals("WDJB-MJHT", card.code)
            assertTrue(log.all<EventPayload.AuthResolved>().isEmpty())

            reader.onEvent(hook(bashStep("PostToolUse", "toolu_1", "gh auth login --web")))
            settle()

            assertEquals(listOf(EventPayload.AuthResolved(card.id)), log.all<EventPayload.AuthResolved>())
            assertEquals(1, log.all<EventPayload.AuthRequired>().size)
        }

    @Test
    fun the_card_goes_when_the_turn_ends_without_the_command_finishing() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            signInRunning(reader)
            val card = log.all<EventPayload.AuthRequired>().single()

            // An Esc at the desk ends the turn with the command still open.
            reader.onEvent(hook(event("Stop", "last_assistant_message" to "Interrupted.")))
            settle()

            assertEquals(listOf(EventPayload.AuthResolved(card.id)), log.all<EventPayload.AuthResolved>())
        }

    @Test
    fun a_pane_is_not_read_for_a_step_that_is_not_a_shell_command() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "read the notes")))
            reader.onEvent(
                hook(
                    event(
                        "PreToolUse",
                        "tool_name" to "Read",
                        "tool_use_id" to "toolu_2",
                        "tool_input" to json("""{"file_path":"/work/weather-app/SIGN-IN.md"}"""),
                    ),
                ),
            )
            io.screen = SIGNING_IN
            settle()

            assertTrue(log.all<EventPayload.AuthRequired>().isEmpty())
        }

    private companion object {
        val SIGNING_IN =
            """
            ⏺ I will sign in to GitHub first.

            ⏺ Bash(gh auth login --web)
              ⎿  ! First copy your one-time code: WDJB-MJHT
                 Open this URL to continue in your web browser: https://github.com/login/device
                 Running…
            ────────────────────────────────────────
            ❯
            ────────────────────────────────────────
            """.trimIndent()
    }
}
