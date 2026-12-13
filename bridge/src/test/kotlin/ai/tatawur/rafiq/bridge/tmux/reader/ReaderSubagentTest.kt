package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Subagents of a Claude pane: each on a thread of its own, and the main thread reads as working while one works,
 * so the phone does not show a session as waiting on you while a subagent is still busy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderSubagentTest {
    private val log = FakeReaderLog()

    private fun TestScope.settle(ms: Long = 5_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun inside(
        agentId: String,
        event: JsonObject,
        agentType: String = "Explore",
    ) = JsonObject(event + ("agent_id" to JsonPrimitive(agentId)) + ("agent_type" to JsonPrimitive(agentType)))

    private fun start(
        agentId: String,
        agentType: String = "Explore",
    ) = event("SubagentStart", "agent_id" to agentId, "agent_type" to agentType)

    private fun stop(
        agentId: String,
        text: String,
        agentType: String = "Explore",
    ) = event("SubagentStop", "agent_id" to agentId, "agent_type" to agentType, "last_assistant_message" to text)

    private fun agentStep(
        name: String,
        description: String,
    ) = event(
        name,
        "tool_name" to "Agent",
        "tool_use_id" to "toolu_agent",
        "tool_input" to
            buildJsonObject {
                put("description", description)
                put("subagent_type", "Explore")
                put("prompt", "List the files.")
            },
    )

    /** A `Stop` whose `background_tasks` lists [running] as subagents still running. */
    private fun stopListing(vararg running: String) =
        event(
            "Stop",
            "last_assistant_message" to "Started it.",
            "background_tasks" to
                JsonArray(
                    running.map {
                        buildJsonObject {
                            put("id", it)
                            put("type", "subagent")
                            put("status", "running")
                            put("agent_type", "Explore")
                            put("description", "Map it")
                        }
                    },
                ),
        )

    private fun threads(id: String) = log.all<EventPayload.ThreadUpdated>().map { it.thread }.filter { it.id == id }

    private fun mainStates() =
        log.all<EventPayload.StatusChanged>().filter { it.threadId == "main" }.map { it.state to it.detail }

    @Test
    fun a_subagents_steps_and_reply_go_to_its_own_thread_and_main_names_its_start_and_end() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git")))
            reader.onEvent(hook(agentStep("PreToolUse", "List .git contents")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(inside("a1", bashStep("PreToolUse", "toolu_s1", "ls .git"))))
            settle(500)
            reader.onEvent(hook(inside("a1", bashStep("PostToolUse", "toolu_s1", "ls .git"))))
            reader.onEvent(hook(stop("a1", "Seven objects.")))
            settle()

            val thread = threads("sub-a1")
            assertEquals(listOf(AgentState.WORKING, AgentState.DONE), thread.map { it.status })
            assertEquals(
                AgentThread(
                    "sub-a1",
                    SESSION,
                    "main",
                    ThreadKind.SUBAGENT,
                    "Explore: List .git contents",
                    AgentState.DONE,
                ),
                thread.last(),
            )
            val cards = log.all<EventPayload.ToolCall>().filter { it.id == "toolu_s1" }
            assertTrue(cards.isNotEmpty())
            assertTrue(cards.all { it.threadId == "sub-a1" && it.inputSummary == "Bash: ls .git" }, cards.toString())
            val reply = log.all<EventPayload.Message>().single { it.role == MessageRole.AGENT }
            assertEquals("sub-a1", reply.threadId)
            assertEquals(listOf("Seven objects."), log.agentTexts())
            val lines =
                log.all<EventPayload.Message>().filter { it.threadId == "main" && it.role == MessageRole.SYSTEM }
            assertEquals(2, lines.size, lines.toString())
        }

    @Test
    fun while_a_background_subagent_works_after_the_turn_ends_the_session_reads_as_working_not_waiting_on_you() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git in the background")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(stopListing("a1")))
            settle()

            assertEquals(AgentState.WORKING to "1 subagent working", mainStates().last())
            assertTrue(mainStates().none { it.first == AgentState.WAITING_ON_YOU }, mainStates().toString())

            reader.onEvent(hook(inside("a1", bashStep("PreToolUse", "toolu_s1", "ls .git"))))
            reader.onEvent(hook(inside("a1", bashStep("PostToolUse", "toolu_s1", "ls .git"))))
            settle()
            assertEquals(AgentState.WORKING, mainStates().last().first, "a step between turns starts no turn")

            reader.onEvent(hook(stop("a1", "Seven objects.")))
            settle()
            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last())
        }

    @Test
    fun an_approval_wins_over_a_working_subagent_and_the_session_reads_as_working_again_once_it_is_answered() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git in the background")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(stopListing("a1")))
            reader.onEvent(hook(inside("a1", bashStep("PreToolUse", "toolu_s1", "rm -rf build"))))
            settle(10)
            val pending = async { reader.onPermission(hook(inside("a1", permission("Bash", bash("rm -rf build"))))) }
            settle(500)
            assertEquals(AgentState.WAITING_ON_YOU to "Waiting for your approval", mainStates().last())
            val approval = log.all<EventPayload.ApprovalRequest>().single()
            assertEquals(
                "sub-a1",
                log.all<EventPayload.ToolCall>().single { it.id == approval.toolCallId }.threadId,
                "the approval sits on the subagent's step",
            )

            // The desk answered: the step ran.
            reader.onEvent(hook(inside("a1", bashStep("PostToolUse", "toolu_s1", "rm -rf build"))))
            settle()
            assertNull(pending.await())
            assertEquals(AgentState.WORKING to "1 subagent working", mainStates().last())
        }

    @Test
    fun a_stop_that_no_longer_lists_a_subagent_settles_it() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(start("a2", "Plan")))
            reader.onEvent(hook(stopListing("a2")))
            settle()

            assertEquals(AgentState.DONE, threads("sub-a1").last().status)
            assertEquals(AgentState.WORKING, threads("sub-a2").last().status)
            assertEquals(AgentState.WORKING to "1 subagent working", mainStates().last())
        }

    @Test
    fun a_stop_whose_start_the_bridge_missed_still_shows_its_reply_on_a_thread_of_its_own() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(stop("a9", "Seven objects.")))
            settle()

            assertEquals(listOf(AgentState.WORKING, AgentState.DONE), threads("sub-a9").map { it.status })
            assertEquals("sub-a9", log.all<EventPayload.Message>().single { it.role == MessageRole.AGENT }.threadId)
        }

    @Test
    fun subagents_end_with_the_claude_code_that_started_them() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(event("SessionEnd", "reason" to "prompt_input_exit")))
            settle()

            assertEquals(AgentState.DONE, threads("sub-a1").last().status)
            assertEquals(AgentState.DONE, mainStates().last().first)
        }

    @Test
    fun a_subagent_whose_agent_process_is_gone_is_settled_by_the_status_poll() =
        runTest {
            val statuses = FakeStatuses()
            val reader = reader(log, statuses = statuses)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "look at .git in the background")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(stopListing("a1")))
            settle()
            assertEquals(AgentState.WORKING, threads("sub-a1").last().status)

            statuses.present = false
            settle()

            assertEquals(AgentState.DONE, threads("sub-a1").last().status)
            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last())
        }

    // Seen on the phone: the bridge restarted while a background subagent ran, marked it done, and the session read
    // "Waiting on you" for the rest of its run.
    @Test
    fun a_subagent_thread_an_earlier_run_left_working_stays_working_until_a_stop_no_longer_lists_it() =
        runTest {
            val left =
                AgentThread("sub-a1", SESSION, "main", ThreadKind.SUBAGENT, "Explore: Map it", AgentState.WORKING)
            log.threads = log.threads + left
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "how is it going?")))
            reader.onEvent(hook(stopListing("a1")))
            settle()

            assertTrue(threads("sub-a1").none { it.status == AgentState.DONE }, threads("sub-a1").toString())
            assertEquals(AgentState.WORKING to "1 subagent working", mainStates().last())

            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "and now?")))
            reader.onEvent(hook(stopListing()))
            settle()
            assertEquals(left.copy(status = AgentState.DONE), threads("sub-a1").last(), "it keeps its title")
            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last())
        }

    // Seen on the phone: a subagent finished, but Chat kept showing it as working. Claude Code still lists a subagent
    // as running in its own SubagentStop and in the Stop right after, and the bridge took that to mean it ran again.
    @Test
    fun a_subagent_that_reported_its_stop_stays_done_when_a_later_stop_still_lists_it_as_running() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "map the repo")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(stop("a1", "Mapped.")))
            reader.onEvent(hook(stopListing("a1")))
            settle()

            assertEquals(AgentState.DONE, threads("sub-a1").last().status)
            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last())
        }

    @Test
    fun a_subagent_that_reported_its_stop_works_again_when_it_is_resumed() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "map the repo")))
            reader.onEvent(hook(start("a1")))
            reader.onEvent(hook(stop("a1", "Mapped.")))
            reader.onEvent(hook(start("a1")))
            settle()

            assertEquals(AgentState.WORKING, threads("sub-a1").last().status)
        }

    // Seen on the phone: a background subagent started before the bridge tracked subagents. Every Stop listed it as
    // running, but the bridge had never seen it start, so the session read "Waiting on you".
    @Test
    fun a_running_subagent_the_bridge_never_saw_start_is_shown_working_from_the_next_stop() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "is spike-ui done?")))
            reader.onEvent(hook(stopListing("a9")))
            settle()

            assertEquals(AgentState.WORKING, threads("sub-a9").last().status)
            assertEquals("Explore: Map it", threads("sub-a9").last().title)
            assertEquals(AgentState.WORKING to "1 subagent working", mainStates().last())

            reader.onEvent(hook(stop("a9", "Mapped.")))
            settle()
            assertEquals(AgentState.DONE, threads("sub-a9").last().status)
            assertEquals(AgentState.WAITING_ON_YOU to "Your turn", mainStates().last())
        }

    @Test
    fun claude_codes_own_helpers_get_no_thread_and_their_steps_stay_on_main() =
        runTest {
            val reader = reader(log)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "compact it")))
            reader.onEvent(hook(start("a-helper", agentType = "")))
            reader.onEvent(hook(inside("a-helper", bashStep("PreToolUse", "toolu_h", "ls"), agentType = "")))
            reader.onEvent(hook(inside("a-helper", bashStep("PostToolUse", "toolu_h", "ls"), agentType = "")))
            settle()

            assertTrue(log.all<EventPayload.ThreadUpdated>().isEmpty())
            assertTrue(log.all<EventPayload.ToolCall>().all { it.threadId == "main" })
        }
}
