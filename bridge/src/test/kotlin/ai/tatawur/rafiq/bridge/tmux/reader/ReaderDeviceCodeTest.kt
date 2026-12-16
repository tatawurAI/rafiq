package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A device code a shell command prints in a Claude Code pane becomes one card, which goes with the command. The
 * pane is read only within the limits ADR 0015 adds to ADR 0013: an allowed session, an open shell step, the
 * lines below it, one read per pane per poll, and nothing but the URL and code leaving the reader.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderDeviceCodeTest {
    private val log = FakeReaderLog()
    private val io = CountingPaneIo(FakePaneIo())

    private fun TestScope.settle(ms: Long = 5_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private suspend fun TestScope.signInRunning(reader: ClaudeReader) {
        reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "sign in to GitHub")))
        reader.onEvent(hook(bashStep("PreToolUse", "toolu_1", "gh auth login --web")))
        io.fake.screen = SIGNING_IN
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

            assertEquals(
                listOf(EventPayload.AuthResolved(card.id, AuthOutcome.COMPLETED)),
                log.all<EventPayload.AuthResolved>(),
            )
            assertEquals(1, log.all<EventPayload.AuthRequired>().size)
        }

    @Test
    fun a_command_that_fails_clears_its_card_as_failed() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            signInRunning(reader)
            val card = log.all<EventPayload.AuthRequired>().single()

            reader.onEvent(hook(bashStep("PostToolUseFailure", "toolu_1", "gh auth login --web")))
            settle()

            assertEquals(
                listOf(EventPayload.AuthResolved(card.id, AuthOutcome.FAILED)),
                log.all<EventPayload.AuthResolved>(),
            )
        }

    @Test
    fun the_card_goes_as_cancelled_when_the_turn_ends_without_the_command_finishing() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            signInRunning(reader)
            val card = log.all<EventPayload.AuthRequired>().single()

            // An Esc at the desk ends the turn with the command still open.
            reader.onEvent(hook(event("Stop", "last_assistant_message" to "Interrupted.")))
            settle()

            assertEquals(
                listOf(EventPayload.AuthResolved(card.id, AuthOutcome.CANCELLED)),
                log.all<EventPayload.AuthResolved>(),
            )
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
            io.fake.screen = SIGNING_IN
            settle()

            // The pane is still read for its turn (ADR 0018), but what a step that is not a shell prints is no card.
            assertTrue(log.all<EventPayload.AuthRequired>().isEmpty())
        }

    @Test
    fun a_pane_is_read_at_most_once_per_status_poll() =
        runTest {
            val statuses = FakeStatuses(AgentStatus.BUSY)
            val reader = reader(log, io, statuses)
            signInRunning(reader)
            settle(30_000)

            assertTrue(io.captures > 0, "the pane was read while the command ran")
            assertTrue(io.captures <= statuses.calls, "${io.captures} reads for ${statuses.calls} polls")
        }

    @Test
    fun a_session_taken_off_the_allow_list_is_not_read_any_more() =
        runTest {
            var allowed = true
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY), allows = { allowed && it == "weather-app" })
            signInRunning(reader)
            val before = io.captures
            assertTrue(before > 0)

            allowed = false
            settle(30_000)

            assertEquals(before, io.captures)
        }

    @Test
    fun a_session_that_is_not_on_the_allow_list_is_never_read() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY), allows = { false })
            signInRunning(reader)
            settle(30_000)

            assertEquals(0, io.captures)
            assertTrue(log.events.isEmpty())
        }

    @Test
    fun a_pane_that_cannot_be_read_puts_up_nothing_and_the_polls_go_on() =
        runTest {
            val statuses = FakeStatuses(AgentStatus.BUSY)
            io.failing = true
            val reader = reader(log, io, statuses)
            signInRunning(reader)
            val polls = statuses.calls
            settle(30_000)

            assertTrue(log.all<EventPayload.AuthRequired>().isEmpty())
            assertTrue(statuses.calls > polls, "the status poll kept running")
        }

    @Test
    fun only_the_url_and_code_leave_the_reader() =
        runTest {
            val reader = reader(log, io, FakeStatuses(AgentStatus.BUSY))
            signInRunning(reader)

            assertEquals(1, log.all<EventPayload.AuthRequired>().size)
            val rest = listOf("I will sign in to GitHub first", "First copy your one-time code", "Running", "GH_TOKEN")
            for (line in rest) {
                assertTrue(log.events.none { line in it.toString() }, "pane text in the log: $line")
            }
        }

    /** Counts pane reads, and fails them when [failing] is set. */
    private class CountingPaneIo(
        val fake: FakePaneIo,
    ) : PaneIo by fake {
        var captures = 0
        var failing = false

        override suspend fun capture(paneId: String): String? {
            captures++
            if (failing) throw IOException("tmux went away")
            return fake.capture(paneId)
        }
    }

    private companion object {
        val SIGNING_IN =
            """
            ⏺ I will sign in to GitHub first.

            ⏺ Bash(gh auth login --web)
              ⎿  ! First copy your one-time code: WDJB-MJHT
                 Open this URL to continue in your web browser: https://github.com/login/device
                 GH_TOKEN=replace-with-a-long-random-value
                 Running…
            ────────────────────────────────────────
            ❯
            ────────────────────────────────────────
            """.trimIndent()
    }
}
