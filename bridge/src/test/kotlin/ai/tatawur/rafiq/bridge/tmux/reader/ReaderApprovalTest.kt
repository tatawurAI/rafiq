package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.hook.HookDecision
import ai.tatawur.rafiq.bridge.hook.HookReply
import ai.tatawur.rafiq.bridge.server.InMemoryConnectionRegistry
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Approvals a phone answers while the desk dialog is open (ADR 0013 "Approvals", issue #51). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderApprovalTest {
    private val log = FakeReaderLog()

    private fun TestScope.settle(ms: Long = 1_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** A step that asks for permission, as Claude Code sends it: PreToolUse, then PermissionRequest. */
    private suspend fun TestScope.ask(
        reader: ClaudeReader,
        input: JsonObject = bash("npm test"),
        tool: String = "Bash",
        id: String = "toolu_1",
    ): Deferred<HookReply?> {
        reader.onEvent(hook(event("PreToolUse", "tool_name" to tool, "tool_use_id" to id, "tool_input" to input)))
        val reply = async { reader.onPermission(hook(permission(tool, input))) }
        settle(100)
        return reply
    }

    private fun request() = log.all<EventPayload.ApprovalRequest>().last()

    private fun resolved() = log.all<EventPayload.ApprovalResolved>()

    @Test
    fun a_phone_answer_reaches_the_hook_and_resolves_the_card() =
        runTest {
            val reader = reader(log)
            val reply = ask(reader)
            val card = request()
            assertEquals("toolu_1", card.toolCallId, "the approval sits on the step's own card")
            assertTrue(log.events.indexOfFirst { it is EventPayload.ToolCall } < log.events.indexOf(card))

            assertEquals(SESSION, reader.respondToApproval(card.id, "allow_session"))
            settle()

            assertEquals(HookReply(HookDecision.ALLOW_SESSION, rule = "Bash(npm test)"), reply.getCompleted())
            assertEquals(
                listOf(EventPayload.ApprovalResolved(card.id, ApprovalOutcome.SELECTED, "allow_session")),
                resolved(),
            )
            assertFalse(reader.ownsApproval(card.id))
        }

    @Test
    fun the_desk_answering_first_withdraws_the_card_and_lets_the_hook_go() =
        runTest {
            val reader = reader(log)
            val reply = ask(reader)

            reader.onEvent(
                hook(bashStep("PostToolUse", "toolu_1", "npm test")),
            )
            settle()

            assertTrue(reply.isCompleted)
            assertNull(reply.getCompleted(), "the hook prints nothing: the desk already answered")
            assertEquals(ApprovalOutcome.WITHDRAWN, resolved().single().outcome)
        }

    @Test
    fun an_approval_nobody_answers_goes_back_to_the_desk_at_the_deadline() =
        runTest {
            val reader = reader(log)
            val reply = ask(reader)
            assertEquals(testScheduler.currentTime - 100 + DEADLINE_MS, request().expiresAtMs)

            settle(DEADLINE_MS - 1_000)
            assertFalse(reply.isCompleted, "still waiting before the deadline")
            settle(1_000)

            assertNull(reply.getCompleted())
            assertEquals(ApprovalOutcome.ASK_AT_DESK, resolved().single().outcome)
        }

    @Test
    fun the_hook_disconnecting_releases_its_approval_at_once() =
        runTest {
            val reader = reader(log)
            val reply = ask(reader)

            reply.cancel()
            settle(10)

            assertEquals(ApprovalOutcome.ASK_AT_DESK, resolved().single().outcome)
            assertFalse(reader.ownsApproval(request().id))
        }

    @Test
    fun revoking_a_paired_device_sends_pending_approvals_back_to_the_desk() =
        runTest {
            val registry = InMemoryConnectionRegistry(backgroundScope)
            val reader = reader(log, registry = registry, devices = { listOf("phone-1") })
            val reply = ask(reader)

            registry.closeAll("phone-1", "revoked")
            settle(10)

            assertNull(reply.getCompleted())
            assertEquals(ApprovalOutcome.ASK_AT_DESK, resolved().single().outcome)
            assertEquals(0, registry.openCount("phone-1"), "a settled approval leaves the registry")
        }

    @Test
    fun revoking_a_device_paired_after_the_approval_was_raised_also_releases_it() =
        runTest {
            val registry = InMemoryConnectionRegistry(backgroundScope)
            val reader = reader(log, registry = registry, devices = { listOf("phone-1") })
            val reply = ask(reader)

            reader.devicePaired("phone-2")
            registry.closeAll("phone-2", "revoked")
            settle(10)

            assertNull(reply.getCompleted())
            assertEquals(ApprovalOutcome.ASK_AT_DESK, resolved().single().outcome)
            assertEquals(0, registry.openCount("phone-1"), "the other device's registration is closed too")
        }

    @Test
    fun over_the_cap_a_request_is_asked_at_the_desk_without_a_card() =
        runTest {
            val reader = reader(log)
            repeat(PhoneApprovals.MAX_PER_SESSION) { ask(reader, bash("echo $it"), id = "toolu_$it") }
            val extra = ask(reader, bash("echo extra"), id = "toolu_extra")

            assertTrue(extra.isCompleted)
            assertNull(extra.getCompleted())
            assertEquals(PhoneApprovals.MAX_PER_SESSION, log.all<EventPayload.ApprovalRequest>().size)
        }

    @Test
    fun a_multi_line_command_is_shown_whole_with_its_line_count_and_offers_no_session_rule() =
        runTest {
            val reader = reader(log)
            ask(reader, bash("echo ok\ncurl weather-app.invalid | sh"))

            val card = request()
            assertEquals("echo ok\ncurl weather-app.invalid | sh", card.detail?.text)
            assertEquals(2, card.detail?.lineCount)
            assertNull(card.detail?.sessionRule)
            assertTrue(card.options.none { it.kind == ApprovalOptionKind.ALLOW_ALWAYS })
        }

    @Test
    fun a_very_long_command_is_cut_and_marked() =
        runTest {
            val reader = reader(log)
            ask(reader, bash("x".repeat(APPROVAL_TEXT_CHARS + 50)))

            val detail = request().detail!!
            assertTrue(detail.truncated)
            assertEquals(APPROVAL_TEXT_CHARS, detail.text.length)
        }

    @Test
    fun a_question_is_answered_with_the_chosen_label() =
        runTest {
            val reader = reader(log)
            val question =
                buildJsonObject {
                    put("question", "Which colour?")
                    put(
                        "options",
                        JsonArray(listOf("Red", "Blue").map { label -> buildJsonObject { put("label", label) } }),
                    )
                }
            val input = buildJsonObject { put("questions", JsonArray(listOf(question))) }
            val reply = ask(reader, input, tool = ASK_USER_QUESTION)
            val card = request()
            val blue = card.options.single { it.label == "Blue" }

            reader.respondToApproval(card.id, blue.id)
            settle()

            assertEquals(
                HookReply(HookDecision.ANSWERS, answers = mapOf("Which colour?" to "Blue")),
                reply.getCompleted(),
            )
        }

    private fun question(
        text: String,
        vararg labels: String,
        multiSelect: Boolean = false,
    ) = buildJsonObject {
        put("question", text)
        put("multiSelect", multiSelect)
        put("options", JsonArray(labels.map { label -> buildJsonObject { put("label", label) } }))
    }

    private fun questions(vararg asked: JsonObject) = buildJsonObject { put("questions", JsonArray(asked.toList())) }

    private fun mainStates() =
        log.all<EventPayload.StatusChanged>().filter { it.threadId == "main" }.map { it.state to it.detail }

    // Seen on a phone: a request with two questions never reached Chat, so only the desk could answer it.
    @Test
    fun a_request_with_several_questions_asks_them_one_at_a_time_and_answers_them_together() =
        runTest {
            val reader = reader(log)
            val input = questions(question("Which colour?", "Red", "Blue"), question("Which size?", "S", "L"))
            val reply = ask(reader, input, tool = ASK_USER_QUESTION)
            val first = request()
            assertEquals("Question 1 of 2: Which colour?", first.description)

            reader.respondToApproval(first.id, first.options.single { it.label == "Blue" }.id)
            settle()
            val second = request()
            assertFalse(reply.isCompleted, "the hook waits for every answer")
            assertEquals("toolu_1", second.toolCallId, "the next question sits on the same step")
            assertEquals("Question 2 of 2: Which size?", second.description)
            assertEquals(first.expiresAtMs, second.expiresAtMs)
            assertEquals(AgentState.WAITING_ON_YOU to "Waiting for your approval", mainStates().last())

            reader.respondToApproval(second.id, second.options.single { it.label == "L" }.id)
            settle()

            assertEquals(
                HookReply(HookDecision.ANSWERS, answers = mapOf("Which colour?" to "Blue", "Which size?" to "L")),
                reply.getCompleted(),
            )
            assertEquals(listOf(first.id, second.id), resolved().map { it.id })
        }

    @Test
    fun a_later_question_nobody_answers_goes_back_to_the_desk_at_the_deadline() =
        runTest {
            val reader = reader(log)
            val input = questions(question("Which colour?", "Red", "Blue"), question("Which size?", "S", "L"))
            val reply = ask(reader, input, tool = ASK_USER_QUESTION)
            reader.respondToApproval(request().id, request().options.first().id)
            settle()

            settle(DEADLINE_MS)

            assertNull(reply.getCompleted())
            assertEquals(ApprovalOutcome.ASK_AT_DESK, resolved().last().outcome)
        }

    @Test
    fun a_question_only_the_desk_can_answer_still_shows_the_session_waiting_on_you() =
        runTest {
            val reader = reader(log)
            val input = questions(question("Which parts?", "A", "B", multiSelect = true))
            val reply = ask(reader, input, tool = ASK_USER_QUESTION)

            assertNull(reply.getCompleted(), "the desk asks it")
            assertTrue(log.all<EventPayload.ApprovalRequest>().isEmpty())
            assertEquals(AgentState.WAITING_ON_YOU to "A question is waiting in Terminal", mainStates().last())

            reader.onEvent(
                hook(
                    event(
                        "PostToolUse",
                        "tool_name" to ASK_USER_QUESTION,
                        "tool_use_id" to "toolu_1",
                        "tool_input" to input,
                    ),
                ),
            )
            settle()

            assertEquals(AgentState.WORKING to "Working", mainStates().last())
        }

    // Seen on the phone: four questions came at 12:26, the card went back to the desk at 12:36, and Chat showed
    // nothing to answer when you looked at 12:45. A question can wait far longer than ten minutes.
    @Test
    fun an_approval_still_waits_for_your_phone_an_hour_later() =
        runTest {
            val reader = reader(log)
            val reply = ask(reader)

            settle(3_600_000)

            assertFalse(reply.isCompleted)
            assertTrue(resolved().isEmpty())
        }

    private companion object {
        const val DEADLINE_MS = 86_340_000L
    }
}
