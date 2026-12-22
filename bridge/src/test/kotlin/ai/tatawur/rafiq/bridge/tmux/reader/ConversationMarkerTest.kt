package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.tmux.PaneInfo
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A pane that moves on to a new Claude Code conversation tells the app with one `conversation_started`, so the
 * phone folds the old chat away instead of running the two together.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMarkerTest {
    @TempDir
    lateinit var dir: Path

    private val log = FakeReaderLog()
    private val first = "00000000-0000-4000-8000-000000000001"
    private val second = "00000000-0000-4000-8000-000000000002"

    private fun TestScope.settle() {
        advanceTimeBy(5_000)
        runCurrent()
    }

    private fun markers() = log.all<EventPayload.ConversationStarted>()

    private fun marker() = log.events.indexOf(markers().single())

    private fun on(
        name: String,
        sessionId: String,
        vararg fields: Pair<String, Any?>,
    ) = event(name, *fields, sessionId = sessionId)

    /** A turn of the conversation [sessionId], with a subagent still working when it ends. */
    private suspend fun TestScope.turnIn(
        reader: ClaudeReader,
        sessionId: String,
        pane: String = PANE,
        pid: Long = PID,
    ) {
        reader.onEvent(hook(on("UserPromptSubmit", sessionId, "prompt" to "map the repo"), pane = pane, pid = pid))
        reader.onEvent(
            hook(on("SubagentStart", sessionId, "agent_id" to "a1", "agent_type" to "Explore"), pane = pane, pid = pid),
        )
        reader.onEvent(hook(display("Looking.", sessionId), pane = pane, pid = pid))
        reader.onEvent(hook(on("Stop", sessionId, "last_assistant_message" to "Looking."), pane = pane, pid = pid))
        settle()
    }

    private fun display(
        text: String,
        sessionId: String,
    ) = on("MessageDisplay", sessionId, "message_id" to "m1", "index" to 0, "final" to true, "delta" to text)

    /** The agent's own session list, with a new process [NEW_PID] that runs [sessionId]. */
    private fun listing(sessionId: String) =
        AgentStatusSource { mapOf(NEW_PID to AgentStatus(NEW_PID, AgentStatus.IDLE, sessionId = sessionId)) }

    private val mainPane = PaneInfo("weather-app", PANE, 100, "/work/weather-app", true)
    private val newPane = PaneInfo("weather-app", NEW_PANE, 300, "/work/weather-app", true)
    private val workerPane = PaneInfo("weather-app", WORKER_PANE, 200, "/work/weather-app", false)

    @Test
    fun clear_marks_a_new_conversation_once_after_the_old_subagents_are_settled() =
        runTest {
            val reader = reader(log)
            turnIn(reader, first)

            reader.onEvent(hook(on("SessionEnd", first, "reason" to "clear")))
            reader.onEvent(hook(on("SessionStart", second, "source" to "clear")))
            reader.onEvent(hook(on("UserPromptSubmit", second, "prompt" to "start over")))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR)), markers())
            val subagentDone =
                log.events.indexOfLast {
                    it is EventPayload.ThreadUpdated && it.thread.id == "sub-a1" && it.thread.status == AgentState.DONE
                }
            assertTrue(subagentDone in 0 until marker(), "the old subagent settles before the marker")
        }

    // Hooks run side by side, so the old session's end can reach the bridge after the new one's start.
    @Test
    fun a_late_hook_from_the_conversation_the_pane_left_sends_no_second_marker() =
        runTest {
            val reader = reader(log)
            turnIn(reader, first)

            reader.onEvent(hook(on("SessionStart", second, "source" to "clear")))
            reader.onEvent(hook(on("SessionEnd", first, "reason" to "clear")))
            reader.onEvent(hook(on("Notification", first, "message" to "late")))
            reader.onEvent(hook(on("UserPromptSubmit", second, "prompt" to "start over")))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR)), markers())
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
            reader.onEvent(hook(on("SessionEnd", first, "reason" to "prompt_input_exit")))
            settle()

            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pid = NEW_PID))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP)), markers())
        }

    // The scan can see the new process before its start hook arrives. It cannot tell how that process started.
    @Test
    fun a_scan_that_sees_the_new_conversation_before_its_start_hook_marks_it_once() =
        runTest {
            val reader = reader(log, statuses = listing(second))
            turnIn(reader, first)

            reader.onScan(listOf(mainPane), mapOf(NEW_PID.toInt() to (100 to "claude")))
            settle()
            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pid = NEW_PID))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.OTHER)), markers())
        }

    @Test
    fun a_step_card_still_held_when_the_conversation_changes_goes_out_before_the_marker() =
        runTest {
            val reader = reader(log, statuses = listing(second))
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "check the build")))
            reader.onEvent(
                hook(
                    on(
                        "PreToolUse",
                        first,
                        "tool_name" to "Bash",
                        "tool_use_id" to "toolu_1",
                        "tool_input" to bash("ls"),
                    ),
                ),
            )
            runCurrent()

            reader.onScan(listOf(mainPane), mapOf(NEW_PID.toInt() to (100 to "claude")))
            settle()

            val card = log.events.indexOfFirst { it is EventPayload.ToolCall && it.id == "toolu_1" }
            assertTrue(card in 0 until marker(), log.events.toString())
        }

    @Test
    fun what_the_new_record_backfills_comes_after_the_marker() =
        runTest {
            val record = dir.resolve("resumed.jsonl")
            Files.writeString(record, userPrompt("earlier question") + assistantText("Resumed reply."))
            val reader = reader(log, projectsDir = dir)
            turnIn(reader, first)

            reader.onEvent(
                hook(on("SessionStart", second, "source" to "resume", "transcript_path" to record.toString())),
            )
            settle()

            val reply =
                log.events.indexOfFirst {
                    it is EventPayload.Message && it.content == listOf(ContentBlock.Markdown("Resumed reply."))
                }
            assertTrue(marker() in 0 until reply, log.events.toString())
        }

    @Test
    fun a_first_start_on_a_thread_with_no_chat_sends_no_marker() =
        runTest {
            val reader = reader(log)

            reader.onEvent(hook(on("SessionStart", first, "source" to "startup")))
            reader.onEvent(hook(on("SessionStart", second, "source" to "clear")))
            settle()

            assertEquals(emptyList(), markers())
        }

    // After a restart the bridge does not know the pane's last conversation. A start hook says one begins now, and
    // the log says the thread has chat to fold.
    @Test
    fun after_a_bridge_restart_a_conversation_that_starts_in_the_pane_is_marked_but_a_compaction_is_not() =
        runTest {
            log.events += EventPayload.Message("old", "main", MessageRole.AGENT, listOf(ContentBlock.Markdown("Old.")))
            val reader = reader(log)

            reader.onEvent(hook(on("SessionStart", second, "source" to "resume")))
            reader.onEvent(hook(on("SessionStart", first, "source" to "compact")))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.RESUME)), markers())
        }

    @Test
    fun a_clear_in_one_pane_marks_only_that_panes_thread() =
        runTest {
            val io = FakePaneIo().apply { paneList = listOf(mainPane, workerPane) }
            val reader = reader(log, io = io)
            turnIn(reader, first)
            turnIn(reader, WORKER_FIRST, pane = WORKER_PANE, pid = WORKER_PID)
            val worker =
                log
                    .all<EventPayload.ThreadUpdated>()
                    .first { it.thread.id.startsWith("pane-") }
                    .thread.id

            reader.onEvent(
                hook(on("SessionStart", WORKER_SECOND, "source" to "clear"), pane = WORKER_PANE, pid = WORKER_PID),
            )
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted(worker, ConversationStartReason.CLEAR)), markers())
        }

    // The main pane's Claude exits and another pane's takes over the main thread: that is another conversation.
    @Test
    fun a_pane_promoted_to_the_main_thread_marks_a_new_conversation_on_it() =
        runTest {
            val reader = reader(log)
            val both = mapOf(PID.toInt() to (100 to "claude"), WORKER_PID.toInt() to (200 to "claude"))
            reader.onScan(listOf(mainPane, workerPane), both)
            settle()
            turnIn(reader, first)
            turnIn(reader, WORKER_FIRST, pane = WORKER_PANE, pid = WORKER_PID)

            reader.onScan(listOf(mainPane, workerPane), mapOf(WORKER_PID.toInt() to (200 to "claude")))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.OTHER)), markers())
        }

    // Killing a tmux session and making a new one under the same name keeps the session id, `tmux-<name>`. The new
    // session's pane is a new pane, and its Claude starts a new conversation on the main thread.
    @Test
    fun a_tmux_session_made_again_under_the_same_name_marks_one_new_conversation_on_the_main_thread() =
        runTest {
            val io = FakePaneIo()
            val reader = reader(log, io = io)
            turnIn(reader, first)
            io.paneList = emptyList()
            reader.onScan(emptyList(), emptyMap())
            settle()

            io.paneList = listOf(newPane)
            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pane = NEW_PANE, pid = NEW_PID))
            reader.onEvent(
                hook(on("UserPromptSubmit", second, "prompt" to "start over"), pane = NEW_PANE, pid = NEW_PID),
            )
            settle()
            reader.onScan(listOf(newPane), mapOf(NEW_PID.toInt() to (300 to "claude")))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP)), markers())
            assertEquals(
                "main",
                log.userMessages().last().let { (id, _) ->
                    log
                        .all<EventPayload.Message>()
                        .single {
                            it.id ==
                                id
                        }.threadId
                },
            )
        }

    // The same after a bridge restart: only the log knows that the main thread has chat.
    @Test
    fun a_tmux_session_made_again_while_the_bridge_was_down_marks_one_new_conversation_from_the_log() =
        runTest {
            log.events += EventPayload.Message("old", "main", MessageRole.AGENT, listOf(ContentBlock.Markdown("Old.")))
            val io = FakePaneIo().apply { paneList = listOf(newPane) }
            val reader = reader(log, io = io)

            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pane = NEW_PANE, pid = NEW_PID))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP)), markers())
        }

    // The scan may find the new session's pane before its start hook arrives.
    @Test
    fun a_tmux_session_made_again_that_the_scan_finds_first_still_marks_one_new_conversation() =
        runTest {
            val io = FakePaneIo()
            val reader = reader(log, io = io, statuses = listing(second))
            turnIn(reader, first)
            io.paneList = emptyList()
            reader.onScan(emptyList(), emptyMap())
            settle()

            io.paneList = listOf(newPane)
            reader.onScan(listOf(newPane), mapOf(NEW_PID.toInt() to (300 to "claude")))
            settle()
            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pane = NEW_PANE, pid = NEW_PID))
            settle()

            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.OTHER)), markers())
        }

    private fun threadOf(text: String) =
        log.all<EventPayload.Message>().last { m -> m.content.any { it == ContentBlock.Text(text) } }.threadId

    // A pane whose first hook is a permission request has a Claude in it, even before any other hook says so.
    @Test
    fun a_pane_whose_first_hook_is_a_permission_request_keeps_the_main_thread() =
        runTest {
            val io = FakePaneIo().apply { paneList = listOf(mainPane, workerPane) }
            val reader = reader(log, io = io)
            val asking = async { reader.onPermission(hook(permission("Bash", bash("rm -rf build")))) }
            settle()

            reader.onEvent(
                hook(
                    on("UserPromptSubmit", WORKER_FIRST, "prompt" to "from the other pane"),
                    pane = WORKER_PANE,
                    pid = WORKER_PID,
                ),
            )
            settle()

            assertTrue(threadOf("from the other pane").startsWith("pane-"), log.events.toString())
            assertEquals(emptyList(), markers())
            asking.cancel()
        }

    // Only a scan that found the main pane empty lets another pane take it. A pid the bridge does not know yet is not
    // a sign of an empty pane.
    @Test
    fun a_main_pane_whose_hooks_carry_no_pid_keeps_the_main_thread() =
        runTest {
            val io = FakePaneIo().apply { paneList = listOf(mainPane, workerPane) }
            val reader = reader(log, io = io)
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "in main"), pid = null))
            settle()

            reader.onEvent(
                hook(
                    on("UserPromptSubmit", WORKER_FIRST, "prompt" to "from the other pane"),
                    pane = WORKER_PANE,
                    pid = WORKER_PID,
                ),
            )
            settle()

            assertEquals("main", threadOf("in main"))
            assertTrue(threadOf("from the other pane").startsWith("pane-"), log.events.toString())
        }

    @Test
    fun a_second_panes_hook_while_claude_restarts_in_the_main_pane_does_not_take_the_main_thread() =
        runTest {
            val io = FakePaneIo().apply { paneList = listOf(mainPane, workerPane) }
            val reader = reader(log, io = io)
            turnIn(reader, first)
            reader.onEvent(hook(on("SessionEnd", first, "reason" to "prompt_input_exit")))
            settle()

            reader.onEvent(
                hook(
                    on("UserPromptSubmit", WORKER_FIRST, "prompt" to "from the other pane"),
                    pane = WORKER_PANE,
                    pid = WORKER_PID,
                ),
            )
            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pid = NEW_PID))
            reader.onEvent(hook(on("UserPromptSubmit", second, "prompt" to "back in main"), pid = NEW_PID))
            settle()

            assertTrue(threadOf("from the other pane").startsWith("pane-"))
            assertEquals("main", threadOf("back in main"))
            assertEquals(listOf(EventPayload.ConversationStarted("main", ConversationStartReason.STARTUP)), markers())
        }

    // `/clear` retires the first conversation, and `claude --resume` of it starts a new process. When no hook of it
    // reaches the bridge, the scan is the only sign.
    @Test
    fun the_scan_rebinds_a_conversation_the_pane_left_when_a_new_process_resumes_it() =
        runTest {
            val reader = reader(log, statuses = listing(first))
            turnIn(reader, first)
            reader.onEvent(hook(on("SessionStart", second, "source" to "clear")))
            reader.onEvent(hook(on("UserPromptSubmit", second, "prompt" to "after the clear")))
            settle()

            reader.onScan(listOf(mainPane), mapOf(NEW_PID.toInt() to (100 to "claude")))
            settle()

            assertEquals(
                listOf(ConversationStartReason.CLEAR, ConversationStartReason.OTHER),
                markers().map { it.reason },
            )
        }

    // Claude killed mid-turn and started again before any scan: no hook ends the turn or settles its approval.
    @Test
    fun a_new_conversation_ends_a_turn_the_old_one_left_open_and_sends_its_approval_back_to_the_desk() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "clean the build")))
            val asking = async { reader.onPermission(hook(permission("Bash", bash("rm -rf build")))) }
            settle()
            val approval = log.all<EventPayload.ApprovalRequest>().single()

            reader.onEvent(hook(on("SessionStart", second, "source" to "startup"), pid = NEW_PID))
            settle()

            val resolved = log.all<EventPayload.ApprovalResolved>().single { it.id == approval.id }
            assertTrue(log.events.indexOf(resolved) in 0 until marker())
            val mainState = log.all<EventPayload.StatusChanged>().last { it.threadId == "main" }.state
            assertTrue(mainState != AgentState.WORKING && mainState != AgentState.WAITING_ON_YOU, mainState.toString())
            asking.cancel()
        }

    private fun mainStates() = log.all<EventPayload.StatusChanged>().filter { it.threadId == "main" }

    // An automatic compaction can report a new id in the middle of a turn. It carries on the same conversation.
    @Test
    fun a_compaction_with_a_new_id_mid_turn_keeps_the_turn_and_its_approval() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "clean the build")))
            val asking = async { reader.onPermission(hook(permission("Bash", bash("rm -rf build")))) }
            settle()

            reader.onEvent(hook(on("SessionStart", second, "source" to "compact")))
            settle()

            assertEquals(emptyList(), log.all<EventPayload.ApprovalResolved>())
            assertEquals(emptyList(), markers())
            assertTrue(mainStates().none { it.state == AgentState.DONE }, mainStates().toString())
            asking.cancel()
        }

    @Test
    fun a_clear_that_ends_an_open_turn_says_the_conversation_was_cleared() =
        runTest {
            val reader = reader(log, statuses = FakeStatuses(AgentStatus.BUSY))
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "map the repo")))
            settle()

            reader.onEvent(hook(on("SessionStart", second, "source" to "clear")))
            settle()

            assertEquals("The conversation was cleared.", mainStates().last { it.state == AgentState.DONE }.detail)
        }

    // A subagent an earlier run of the bridge left working belongs to the pane that ran it, not to a new pane that
    // takes the main thread after that one went away.
    @Test
    fun a_pane_that_takes_the_main_thread_does_not_take_the_old_panes_stored_subagents() =
        runTest {
            log.threads =
                log.threads +
                AgentThread("sub-a1", SESSION, "main", ThreadKind.SUBAGENT, "Explore: Map it", AgentState.WORKING)
            val io = FakePaneIo()
            val reader = reader(log, io = io, statuses = listing(second))
            reader.onEvent(hook(on("UserPromptSubmit", first, "prompt" to "how is it going?")))
            settle()
            io.paneList = emptyList()
            reader.onScan(emptyList(), emptyMap())
            settle()

            // The scan finds the new pane first, so no start hook settles anything.
            io.paneList = listOf(newPane)
            reader.onScan(listOf(newPane), mapOf(NEW_PID.toInt() to (300 to "claude")))
            settle()
            reader.onEvent(
                hook(on("UserPromptSubmit", second, "prompt" to "start over"), pane = NEW_PANE, pid = NEW_PID),
            )
            reader.onEvent(hook(on("Stop", second, "last_assistant_message" to ""), pane = NEW_PANE, pid = NEW_PID))
            settle()

            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last().let { it.state to it.detail })
        }

    private companion object {
        const val NEW_PANE = "%9"
        const val NEW_PID = 4343L
        const val WORKER_PANE = "%5"
        const val WORKER_PID = 5151L
        const val WORKER_FIRST = "00000000-0000-4000-8000-0000000000a1"
        const val WORKER_SECOND = "00000000-0000-4000-8000-0000000000a2"
    }
}
