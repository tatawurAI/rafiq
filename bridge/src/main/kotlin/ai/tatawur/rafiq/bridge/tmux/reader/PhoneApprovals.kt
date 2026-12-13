package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.hook.HookDecision
import ai.tatawur.rafiq.bridge.hook.HookReply
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.ApprovalOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    /** The question this card asks, for an `AskUserQuestion` request. Its options are the answer labels. */
    val question: JsonObject?,
    val options: List<ApprovalOption>,
    val reply: CompletableDeferred<HookReply?>,
    /** Which of the request's questions this card asks, counted from 0. A phone answers them one at a time. */
    val part: Int = 0,
    /** The answers given to the request's earlier questions, by question text. */
    val answers: Map<String, String> = emptyMap(),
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
     * Builds an approval for a request, or null when a phone cannot answer it: a question where you pick several
     * options, or one with no options, goes to the desk. A request with several questions asks the first; the
     * phone gets the next once you answer it.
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
        val question = questions?.first()
        val rule = sessionRuleFor(toolName, toolInput)
        val options = if (toolName == ASK_USER_QUESTION) answerOptions(question) else toolOptions(toolName, rule)
        return options?.let {
            PendingPhoneApproval(
                id = id,
                sessionId = sessionId,
                paneId = paneId,
                toolName = toolName,
                toolInput = toolInput,
                toolCallId = toolCallId ?: "perm-$id",
                rule = rule,
                question = question,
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

                !answerWith(approval, optionId) -> {
                    SessionException.Conflict("approval_gone", "That approval is already resolved.")
                }

                else -> {
                    null
                }
            }
        if (refusal != null) throw refusal
        return checkNotNull(approval).sessionId
    }

    /** Settles [approval] with your answer, or moves on to its request's next question. False if it settled. */
    private suspend fun answerWith(
        approval: PendingPhoneApproval,
        optionId: String,
    ): Boolean {
        val next =
            nextQuestion(approval, optionId)
                ?: return settle(approval.id, ApprovalOutcome.SELECTED, optionId, replyFor(approval, optionId))
        val swapped =
            lock.withLock {
                (pending.remove(approval.id) != null).also { if (it) pending[next.id] = next }
            }
        if (swapped) moveOn(approval, optionId, next)
        return swapped
    }

    private suspend fun moveOn(
        approval: PendingPhoneApproval,
        optionId: String,
        next: PendingPhoneApproval,
    ) {
        approval.revocations.forEach(AutoCloseable::close)
        log.append(approval.sessionId, EventPayload.ApprovalResolved(approval.id, ApprovalOutcome.SELECTED, optionId))
        log.append(next.sessionId, approvalRequest(next, next.expiresAtMs))
        for (device in devices()) register(next, device)
        onSettled(approval)
    }

    /** The card for the question after [approval]'s, once [optionId] answers it, or null when none is left. */
    private fun nextQuestion(
        approval: PendingPhoneApproval,
        optionId: String,
    ): PendingPhoneApproval? {
        val questions = approval.question?.let { phoneQuestions(approval.toolInput) }
        val question = questions?.getOrNull(approval.part + 1)
        if (question == null || !optionId.startsWith(ANSWER)) return null
        val id = "tap_" + UUID.randomUUID().toString().replace("-", "")
        return PendingPhoneApproval(
            id = id,
            sessionId = approval.sessionId,
            paneId = approval.paneId,
            toolName = approval.toolName,
            toolInput = approval.toolInput,
            toolCallId = approval.toolCallId,
            rule = null,
            question = question,
            options = checkNotNull(answerOptions(question)),
            reply = approval.reply,
            part = approval.part + 1,
            answers = answersWith(approval, optionId),
        ).also { it.expiresAtMs = approval.expiresAtMs }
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
    val asked = approval.question?.let { buildJsonObject { put("questions", JsonArray(listOf(it))) } }
    val input = asked ?: approval.toolInput
    val detail = approvalDetail(approval.toolName, input, approval.rule)
    val count = phoneQuestions(approval.toolInput)?.size ?: 1
    val part = if (asked != null && count > 1) "Question ${approval.part + 1} of $count: " else ""
    return EventPayload.ApprovalRequest(
        id = approval.id,
        toolCallId = approval.toolCallId,
        description = part + approvalDescription(approval.toolName, input, detail),
        options = approval.options,
        expiresAtMs = expiresAtMs,
        detail = detail,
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
private fun answerOptions(question: JsonObject?): List<ApprovalOption>? {
    val labels =
        question
            ?.takeIf { it.bool("multiSelect") != true }
            ?.arr("options")
            .orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("label") }
    return labels.takeIf { it.isNotEmpty() }?.let { found ->
        found.mapIndexed { index, label -> ApprovalOption("$ANSWER$index", ApprovalOptionKind.ALLOW_ONCE, label) } +
            ApprovalOption(DENY, ApprovalOptionKind.DENY, "Skip the question")
    }
}

private fun replyFor(
    approval: PendingPhoneApproval,
    optionId: String,
): HookReply =
    when {
        optionId == DENY && approval.question != null -> {
            HookReply(HookDecision.DENY, message = "The question was skipped from the phone.")
        }

        optionId == DENY -> {
            HookReply(HookDecision.DENY, message = "Denied from the phone.")
        }

        optionId == ALLOW_SESSION -> {
            HookReply(HookDecision.ALLOW_SESSION, rule = approval.rule)
        }

        optionId.startsWith(ANSWER) -> {
            HookReply(HookDecision.ANSWERS, answers = answersWith(approval, optionId))
        }

        else -> {
            HookReply(HookDecision.ALLOW)
        }
    }

/** The answers so far once [optionId] answers [approval]'s question, by question text. */
private fun answersWith(
    approval: PendingPhoneApproval,
    optionId: String,
): Map<String, String> {
    val label = approval.options.first { it.id == optionId }.label
    return approval.answers + (approval.question?.str("question").orEmpty() to label)
}

/**
 * The questions of an `AskUserQuestion` call when a phone can answer every one: each has its text and options,
 * and none asks you to pick several. Null otherwise, and the desk asks them.
 */
internal fun phoneQuestions(input: JsonObject): List<JsonObject>? {
    val questions = input.arr("questions")?.map { it as? JsonObject ?: return null }
    val answerable =
        questions?.all { q -> !q.str("question").isNullOrBlank() && answerOptions(q) != null } == true &&
            questions.map { it.str("question") }.toSet().size == questions.size
    return questions?.takeIf { answerable && it.isNotEmpty() }
}
