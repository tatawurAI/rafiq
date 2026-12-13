package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.hook.HookDecision
import ai.tatawur.rafiq.bridge.hook.HookReply
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.ApprovalQuestion
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION
import ai.tatawur.rafiq.protocol.QuestionOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A permission request from a pane, held while a phone may answer it. */
@Suppress("LongParameterList") // A record of one request. Every field is read when it is shown or answered.
internal class PendingPhoneApproval(
    val id: String,
    val sessionId: String,
    val paneId: String,
    val toolName: String,
    val toolInput: JsonObject,
    val toolCallId: String,
    val rule: String?,
    /** The questions of an `AskUserQuestion` request, all answered together. Null for any other tool. */
    val questions: List<JsonObject>?,
    val options: List<ApprovalOption>,
    val reply: CompletableDeferred<HookReply?>,
) {
    /** When the phone's turn to answer ends. Every card of one request shares it. */
    var expiresAtMs: Long = 0

    /** Registrations with the connection registry, closed when the approval settles. */
    val revocations = CopyOnWriteArrayList<AutoCloseable>()

    /** The devices registered for, so a device is registered once. */
    val devices: MutableSet<String> = ConcurrentHashMap.newKeySet()
}

/**
 * The approvals a phone can answer for tmux sessions (ADR 0013 "Approvals", guards 6 and 9, issue #51).
 *
 * Each approval settles exactly once, and whoever settles it first wins: you on a phone, the desk (the tool
 * ran, or the turn moved on), the deadline, the hook going away, or a revoked device. Removing the entry from
 * [pending] is the arbiter, so two of them racing cannot both write an [EventPayload.ApprovalResolved].
 *
 * Revocation: an approval is not tied to one phone. Every paired device can answer it, so revoking any of them
 * settles every pending approval as [ApprovalOutcome.ASK_AT_DESK]. The desk dialog stays open the whole time,
 * so nothing is lost but the card.
 *
 * @param devices the ids of the devices that are paired now, for the revocation rule.
 * @param onSettled runs after an approval settled, so the session can update its status.
 */
@Suppress("TooManyFunctions") // Each way an approval can settle is its own entry point.
internal class PhoneApprovals(
    private val log: ReaderLog,
    private val registry: ConnectionRegistry?,
    private val devices: suspend () -> List<String>,
    private val onSettled: suspend (PendingPhoneApproval) -> Unit,
    private val maxPerSession: Int = MAX_PER_SESSION,
    private val maxTotal: Int = MAX_TOTAL,
) {
    private val pending = ConcurrentHashMap<String, PendingPhoneApproval>()

    /**
     * Guards every removal from [pending], and the swap from one question of a request to the next, so whoever
     * settles a request always finds the card that holds it.
     */
    private val lock = Mutex()

    fun owns(approvalId: String): Boolean = pending.containsKey(approvalId)

    fun hasPendingFor(paneId: String): Boolean = pending.values.any { it.paneId == paneId }

    fun pendingFor(paneId: String): List<PendingPhoneApproval> = pending.values.filter { it.paneId == paneId }

    /** False when another approval would go over a cap, in which case the request is asked at the desk. */
    fun hasRoomFor(sessionId: String): Boolean =
        pending.size < maxTotal && pending.values.count { it.sessionId == sessionId } < maxPerSession

    /**
     * Builds an approval for a request, or null when a phone cannot answer it: a question with no options goes to
     * the desk. One question with a single choice offers its labels as options. Any other set of questions offers
     * one option that sends every answer together, as [ApprovalAnswer] answers.
     */
    fun build(
        sessionId: String,
        paneId: String,
        toolName: String,
        toolInput: JsonObject,
        toolCallId: String?,
    ): PendingPhoneApproval? {
        val id = "tap_" + UUID.randomUUID().toString().replace("-", "")
        val questions = if (toolName == ASK_USER_QUESTION) phoneQuestions(toolInput) ?: return null else null
        val rule = sessionRuleFor(toolName, toolInput)
        val options = if (questions != null) questionOptions(questions) else toolOptions(toolName, rule)
        return options.let {
            PendingPhoneApproval(
                id = id,
                sessionId = sessionId,
                paneId = paneId,
                toolName = toolName,
                toolInput = toolInput,
                toolCallId = toolCallId ?: "perm-$id",
                rule = rule,
                questions = questions,
                options = it,
                reply = CompletableDeferred(),
            )
        }
    }

    /** Starts holding [approval], after its request is in the log. */
    suspend fun hold(approval: PendingPhoneApproval) {
        pending[approval.id] = approval
        for (device in devices()) register(approval, device)
    }

    /** A device paired after some approvals were raised must release them too when it is revoked. */
    fun devicePaired(deviceId: String) {
        pending.values.forEach { register(it, deviceId) }
    }

    private fun register(
        approval: PendingPhoneApproval,
        device: String,
    ) {
        if (registry == null || !approval.devices.add(device)) return
        approval.revocations +=
            registry.register(device, REGISTRY_KIND) { settle(approval.id, ApprovalOutcome.ASK_AT_DESK) }
        // A revoke that raced the registration may have settled it already. Nothing is left to close then.
        if (!pending.containsKey(approval.id)) approval.revocations.forEach(AutoCloseable::close)
    }

    /**
     * Your answer from a phone.
     *
     * @throws SessionException.NotFound when no approval has this id.
     * @throws SessionException.Invalid when [optionId] is not one of its options.
     * @throws SessionException.Conflict when it settled while the answer was on its way.
     * @return the session the approval belongs to.
     */
    suspend fun answer(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>? = null,
    ): String {
        val approval = pending[approvalId]
        // The settle runs only once the answer is known to be valid, and it is what can still lose a race.
        val refusal =
            when {
                approval == null -> {
                    SessionException.NotFound("approval_not_found", "No pending approval '$approvalId'.")
                }

                approval.options.none { it.id == optionId } -> {
                    SessionException.Invalid("invalid_option", "That is not one of the approval's options.")
                }

                optionId == QUESTION_ANSWERS_OPTION && !fits(answers, approval.questions) -> {
                    SessionException.Invalid("invalid_answers", "Answer every question with one of its options.")
                }

                !settle(approvalId, ApprovalOutcome.SELECTED, optionId, replyFor(approval, optionId, answers)) -> {
                    SessionException.Conflict("approval_gone", "That approval is already resolved.")
                }

                else -> {
                    null
                }
            }
        if (refusal != null) throw refusal
        return checkNotNull(approval).sessionId
    }

    /**
     * Settles [approvalId] once. [reply] goes to the waiting hook, and null tells it to ask at the desk.
     *
     * @return false when it had already settled.
     */
    suspend fun settle(
        approvalId: String,
        outcome: ApprovalOutcome,
        optionId: String? = null,
        reply: HookReply? = null,
    ): Boolean {
        val approval = lock.withLock { pending.remove(approvalId) } ?: return false
        finish(approval, outcome, optionId, reply)
        return true
    }

    /**
     * Settles whichever card holds the request that waits on [reply]: the first question's card, or a later one.
     *
     * @return false when the request had already settled.
     */
    suspend fun settleRequest(
        reply: CompletableDeferred<HookReply?>,
        outcome: ApprovalOutcome,
    ): Boolean {
        val approval =
            lock.withLock {
                pending.values.firstOrNull { it.reply === reply }?.also { pending.remove(it.id) }
            } ?: return false
        finish(approval, outcome, null, null)
        return true
    }

    private suspend fun finish(
        approval: PendingPhoneApproval,
        outcome: ApprovalOutcome,
        optionId: String?,
        reply: HookReply?,
    ) {
        approval.reply.complete(reply)
        approval.revocations.forEach(AutoCloseable::close)
        log.append(approval.sessionId, EventPayload.ApprovalResolved(approval.id, outcome, optionId))
        onSettled(approval)
    }

    /** The desk answered first: the tool ran or was refused. Matched by tool use id, or by name and input. */
    suspend fun withdrawForTool(
        paneId: String,
        toolUseId: String?,
        toolName: String?,
        toolInput: JsonObject?,
    ) {
        pending.values
            .filter {
                it.paneId == paneId &&
                    (it.toolCallId == toolUseId || (it.toolName == toolName && it.toolInput == toolInput))
            }.forEach { settle(it.id, ApprovalOutcome.WITHDRAWN) }
    }

    /** The agent in [paneId] stopped waiting: its turn ended, it was interrupted, or it exited. */
    suspend fun withdrawForPane(
        paneId: String,
        outcome: ApprovalOutcome = ApprovalOutcome.WITHDRAWN,
    ) {
        pendingFor(paneId).forEach { settle(it.id, outcome) }
    }

    companion object {
        const val MAX_PER_SESSION = 3
        const val MAX_TOTAL = 10
        private const val REGISTRY_KIND = "approval"
    }
}

private const val ALLOW = "allow"
private const val ALLOW_SESSION = "allow_session"
private const val DENY = "deny"
private const val ANSWER = "answer:"

/** The event that shows [approval] on the phone. */
internal fun approvalRequest(
    approval: PendingPhoneApproval,
    expiresAtMs: Long,
): EventPayload.ApprovalRequest {
    val detail = approvalDetail(approval.toolName, approval.toolInput, approval.rule)
    val count = approval.questions?.size ?: 0
    val lead = if (count > 1) "$count questions: " else ""
    return EventPayload.ApprovalRequest(
        id = approval.id,
        toolCallId = approval.toolCallId,
        description = lead + approvalDescription(approval.toolName, approval.toolInput, detail),
        options = approval.options,
        expiresAtMs = expiresAtMs,
        detail = detail,
        questions = approval.questions?.map(::wireQuestion),
    )
}

private fun toolOptions(
    tool: String,
    rule: String?,
): List<ApprovalOption> =
    listOfNotNull(
        ApprovalOption(ALLOW, ApprovalOptionKind.ALLOW_ONCE, "Allow"),
        rule?.let { ApprovalOption(ALLOW_SESSION, ApprovalOptionKind.ALLOW_ALWAYS, sessionRuleLabel(tool)) },
        ApprovalOption(DENY, ApprovalOptionKind.DENY, "Deny"),
    )

/** One option per answer of a single question. Null for a question a phone cannot answer, which goes to the desk. */
private fun replyFor(
    approval: PendingPhoneApproval,
    optionId: String,
    answers: Map<String, String>?,
): HookReply =
    when {
        optionId == QUESTION_ANSWERS_OPTION -> {
            HookReply(HookDecision.ANSWERS, answers = answers)
        }

        optionId == DENY && approval.questions != null -> {
            HookReply(HookDecision.DENY, message = "The question was skipped from the phone.")
        }

        optionId == DENY -> {
            HookReply(HookDecision.DENY, message = "Denied from the phone.")
        }

        optionId == ALLOW_SESSION -> {
            HookReply(HookDecision.ALLOW_SESSION, rule = approval.rule)
        }

        optionId.startsWith(ANSWER) -> {
            val label = approval.options.first { it.id == optionId }.label
            val question =
                approval.questions
                    ?.single()
                    ?.str("question")
                    .orEmpty()
            HookReply(HookDecision.ANSWERS, answers = mapOf(question to label))
        }

        else -> {
            HookReply(HookDecision.ALLOW)
        }
    }

/**
 * The questions of an `AskUserQuestion` call when a phone can answer every one: each has its text and at least one
 * option, and no two share a text. Null otherwise, and the desk asks them.
 */
internal fun phoneQuestions(input: JsonObject): List<JsonObject>? {
    val questions = input.arr("questions")?.map { it as? JsonObject ?: return null }
    val answerable =
        questions?.all { q -> !q.str("question").isNullOrBlank() && labelsOf(q).isNotEmpty() } == true &&
            questions.map { it.str("question") }.toSet().size == questions.size
    return questions?.takeIf { answerable && it.isNotEmpty() }
}

private fun labelsOf(question: JsonObject): List<String> =
    question
        .arr("options")
        .orEmpty()
        .mapNotNull { (it as? JsonObject)?.str("label") }
        .filter(String::isNotBlank)

private fun isMulti(question: JsonObject): Boolean = question.bool("multiSelect") == true

/** One question with a single choice keeps its labels as buttons. Any other set is answered as a whole. */
private fun questionOptions(questions: List<JsonObject>): List<ApprovalOption> {
    val only = questions.singleOrNull()?.takeIf { !isMulti(it) }
    val answers =
        only?.let {
            labelsOf(it).mapIndexed {
                i,
                label,
                ->
                ApprovalOption("$ANSWER$i", ApprovalOptionKind.ALLOW_ONCE, label)
            }
        }
            ?: listOf(ApprovalOption(QUESTION_ANSWERS_OPTION, ApprovalOptionKind.ALLOW_ONCE, "Send answers"))
    return answers + ApprovalOption(DENY, ApprovalOptionKind.DENY, "Skip the questions")
}

/**
 * True when [answers] answers every one of [questions] and nothing else: a single-choice question with one of its
 * labels, and a multiple-choice one with distinct labels of its own joined by ", ", as Claude Code sends them.
 */
private fun fits(
    answers: Map<String, String>?,
    questions: List<JsonObject>?,
): Boolean {
    if (answers == null || questions == null || answers.size != questions.size) return false
    return questions.all { q ->
        val labels = labelsOf(q)
        val chosen = answers[q.str("question")]?.split(MULTI_JOIN) ?: emptyList()
        chosen.isNotEmpty() && chosen.all { it in labels } && chosen.toSet().size == chosen.size &&
            (isMulti(q) || chosen.size == 1)
    }
}

private fun wireQuestion(question: JsonObject): ApprovalQuestion =
    ApprovalQuestion(
        question = question.str("question").orEmpty(),
        header = question.str("header"),
        options =
            question.arr("options").orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { option ->
                option.str("label")?.takeIf(String::isNotBlank)?.let { QuestionOption(it, option.str("description")) }
            },
        multiSelect = isMulti(question),
    )

private const val MULTI_JOIN = ", "
