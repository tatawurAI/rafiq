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

    private fun TestScope.settle() {
        advanceTimeBy(5_000)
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

    private fun Path.append(text: String) {
        Files.writeString(this, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
