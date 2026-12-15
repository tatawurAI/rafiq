package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals

/** Messages other agents send a Claude Code session show in Chat as notes from them, never as yours. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentMessagesTest {
    @TempDir
    lateinit var dir: Path

    private val log = FakeReaderLog()

    private fun TestScope.settle(ms: Long = 5_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun FakeReaderLog.notes(): List<String> =
        all<EventPayload.Message>()
            .filter { it.role == MessageRole.SYSTEM }
            .map { (it.content.single() as ContentBlock.Markdown).markdown }

    @Test
    fun each_kind_of_agent_message_shows_as_a_note_from_its_sender_without_the_tags() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val wrapped =
                listOf(
                    "<agent-message from=\"reviewer\">Looks good.</agent-message>",
                    "<teammate-message teammate_id=\"team-lead\" summary=\"Next task\">\nStart on the docs.\n" +
                        "</teammate-message>",
                    "<cross-session-message from=\"worker [3fa9c1]\">Tests pass here.</cross-session-message>",
                )
            wrapped.forEach { reader.onEvent(hook(event("UserPromptSubmit", "prompt" to it))) }
            settle()

            assertEquals(emptyList(), log.userMessages())
            assertEquals(
                listOf(
                    "**From reviewer**\n\nLooks good.",
                    "**From team-lead**\n\nStart on the docs.",
                    "**From worker 3fa9c1**\n\nTests pass here.",
                ),
                log.notes(),
            )
        }

    @Test
    fun an_idle_notice_is_not_shown_and_a_message_sent_with_it_is() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val idle = "{\"type\":\"idle_notification\",\"from\":\"android\",\"idleReason\":\"available\"}"
            reader.onEvent(
                hook(
                    event(
                        "UserPromptSubmit",
                        "prompt" to "<teammate-message teammate_id=\"android\">$idle</teammate-message>",
                    ),
                ),
            )
            reader.onEvent(
                hook(
                    event(
                        "UserPromptSubmit",
                        "prompt" to
                            "<teammate-message teammate_id=\"android\">$idle</teammate-message>\n" +
                            "<teammate-message teammate_id=\"bridge\">Pushed.</teammate-message>",
                    ),
                ),
            )
            settle()

            assertEquals(emptyList(), log.userMessages())
            assertEquals(listOf("**From bridge**\n\nPushed."), log.notes())
        }

    @Test
    fun a_prompt_you_type_that_quotes_a_tag_is_still_yours() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val quoted = "Why does <agent-message from=\"x\">hi</agent-message> show in Chat?"
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to quoted)))
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "fix the build")))
            settle()

            assertEquals(listOf(quoted, "fix the build"), log.userMessages().map { it.second })
            assertEquals(emptyList(), log.notes())
        }

    @Test
    fun text_of_yours_after_an_agent_message_shows_as_yours() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            reader.onEvent(
                hook(event("UserPromptSubmit", "prompt" to "<agent-message from=\"qa\">Done.</agent-message>\nthanks")),
            )
            settle()

            assertEquals(listOf("**From qa**\n\nDone."), log.notes())
            assertEquals(listOf("thanks"), log.userMessages().map { it.second })
        }

    @Test
    fun a_sender_name_cannot_pass_for_rafiqs_own_words() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val name = "**Rafiq**‮" + "x".repeat(100)
            reader.onEvent(
                hook(event("UserPromptSubmit", "prompt" to "<agent-message from=\"$name\">hi</agent-message>")),
            )
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "<agent-message>hi</agent-message>")))
            settle()

            assertEquals(
                listOf("**From Rafiq${"x".repeat(55)}**\n\nhi", "**From another agent**\n\nhi"),
                log.notes(),
            )
        }

    @Test
    fun an_agent_message_in_the_record_shows_as_a_note_and_a_task_notice_not_at_all() =
        runTest {
            val io = FakePaneIo()
            val statuses = FakeStatuses()
            val record = dir.resolve("record.jsonl").also { Files.createFile(it) }
            val offsets = ReaderOffsets(dir.resolve("offsets.json"))
            val path = "transcript_path" to record.toString()
            val first = reader(log, io, statuses, offsets = offsets, projectsDir = dir)
            first.onEvent(hook(event("UserPromptSubmit", "prompt" to "push it", "prompt_id" to "p-1", path)))
            first.onEvent(hook(display("Pushed.", path)))
            first.onEvent(hook(event("Stop", "last_assistant_message" to "Pushed.", path)))
            advanceTimeBy(100)
            record.append(userPrompt("push it", promptId = "p-1") + assistantText("Pushed."))
            settle()
            first.close()
            // While the bridge is down, a teammate writes and a background task ends.
            val wrapped = "<teammate-message teammate_id=\"team-lead\">Rebase now.</teammate-message>"
            record.append(
                userPrompt(wrapped, promptId = "p-2") + assistantText("Rebased.") +
                    userPrompt("<task-notification>\n<status>completed</status>", promptId = "p-3"),
            )

            val second = reader(log, io, statuses, offsets = offsets, projectsDir = dir)
            second.onEvent(hook(event("Notification", "message" to "Claude is waiting for your input", path)))
            settle()

            assertEquals(listOf("push it"), log.userMessages().map { it.second })
            assertEquals(listOf("**From team-lead**\n\nRebase now."), log.notes())
            assertEquals(listOf("Pushed.", "Rebased."), log.agentTexts())
        }

    @Test
    fun a_prompt_from_your_phone_stays_yours_whatever_it_holds() =
        runTest {
            val statuses = FakeStatuses()
            val io = FakePaneIo()
            val reader = reader(log, io = io, statuses = statuses)
            reader.onEvent(hook(event("SessionStart", "source" to "startup")))
            settle()
            val wrapped = "<teammate-message teammate_id=\"team-lead\">Rebase now.</teammate-message>"
            val idle = "<teammate-message teammate_id=\"qa\">{\"type\":\"idle_notification\"}</teammate-message>"
            for ((n, text) in listOf(wrapped, idle).withIndex()) {
                statuses.status = AgentStatus.BUSY
                reader.prompt(SESSION, text, "c-$n")
                statuses.status = AgentStatus.IDLE
                reader.onEvent(hook(event("Stop", "last_assistant_message" to "Done.")))
                settle(500)
                reader.onEvent(hook(event("UserPromptSubmit", "prompt" to text, "prompt_id" to "p-$n")))
                settle()
            }

            assertEquals(listOf(wrapped, idle), log.userMessages().map { it.second })
            assertEquals(emptyList(), log.notes())
        }

    @Test
    fun a_message_that_quotes_its_own_closing_tag_is_shown_whole() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val prompt =
                "<agent-message from=\"qa\">End it with </agent-message> on its own.</agent-message>\n" +
                    "<agent-message from=\"docs\">Noted.</agent-message>"
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to prompt)))
            settle()

            assertEquals(
                listOf("**From qa**\n\nEnd it with </agent-message> on its own.", "**From docs**\n\nNoted."),
                log.notes(),
            )
            assertEquals(emptyList(), log.userMessages())
        }

    @Test
    fun claude_codes_own_text_after_a_message_is_not_shown_as_yours() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val after =
                listOf(
                    "<task-notification>\n<status>completed</status>\n</task-notification>",
                    "<system-reminder>The date changed.</system-reminder>",
                    "<local-command-stdout>ok</local-command-stdout>",
                )
            for ((n, text) in after.withIndex()) {
                val prompt = "<agent-message from=\"qa\">Check $n done.</agent-message>\n$text"
                reader.onEvent(hook(event("UserPromptSubmit", "prompt" to prompt)))
            }
            settle()

            assertEquals(emptyList(), log.userMessages())
            assertEquals(3, log.notes().size)
        }

    @Test
    fun a_stray_quote_in_the_header_still_names_the_sender() =
        runTest {
            val reader = reader(log, projectsDir = dir)
            val prompt = "<agent-message from=\"qa\" summary=\"say \"hi\"\">Hello.</agent-message>"
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to prompt)))
            settle()

            assertEquals(listOf("**From qa**\n\nHello."), log.notes())
            assertEquals(emptyList(), log.userMessages())
        }

    @Test
    fun a_message_with_no_prompt_id_shows_once_when_the_record_catches_up() =
        runTest {
            val record = dir.resolve("record.jsonl").also { Files.createFile(it) }
            val reader = reader(log, projectsDir = dir)
            val path = "transcript_path" to record.toString()
            val wrapped = "<agent-message from=\"qa\">Checked.</agent-message>"
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to wrapped, path)))
            advanceTimeBy(100)
            reader.onEvent(hook(event("Stop", "last_assistant_message" to "Thanks.", path)))
            advanceTimeBy(300)
            record.append(userPrompt(wrapped) + assistantText("Thanks."))
            settle()
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "next", path)))
            reader.onEvent(hook(event("Stop", "last_assistant_message" to "Done.", path)))
            settle()

            assertEquals(listOf("**From qa**\n\nChecked."), log.notes())
        }

    private fun Path.append(text: String) {
        Files.writeString(this, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
