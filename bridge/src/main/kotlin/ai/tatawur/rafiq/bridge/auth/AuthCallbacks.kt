package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.api.AuthCallbackRequest
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/**
 * The work behind `POST /auth/{id}/callback`: checks the redirect your phone caught against its flow and sends it,
 * at most once, to the tool waiting on your server (ADR 0015, "What the bridge requests"). The route only reads the
 * body and writes the answer.
 *
 * In order, each step stopping at the first failure, with nothing sent:
 *
 * 1. [admit]: at most [CallbackRateLimit] calls per device, counted before anything else.
 * 2. The body is an [AuthCallbackRequest].
 * 3. The flow exists, is a redirect flow, is open and has not expired.
 * 4. The URL passes [CallbackUrlPolicy.check] for the flow's port, path and `state`.
 * 5. The flow's port is still eligible for the flow's session, checked now ([SessionPorts.check]).
 * 6. The flow moves from open to used in one step ([AuthFlows.claim]).
 *
 * Then [LoopbackRelay] sends the request. A connection that does not open puts the flow back
 * ([AuthFlows.connectFailed]). Anything else spends it, and `auth_resolved` is `completed` for a 2xx or 3xx
 * answer and `failed` otherwise.
 *
 * The URL is never logged, audited, stored or put in a message. Every call leaves one audit line with the device,
 * the flow, its session, provider and port, and how it ended.
 */
class AuthCallbacks(
    private val flows: AuthFlows,
    private val ports: SessionPorts,
    private val relay: LoopbackRelay,
    private val audit: AuditLog,
    private val limit: CallbackRateLimit = CallbackRateLimit(),
) {
    /** How a callback ended, for the route to answer. */
    sealed interface Outcome {
        /** The request was sent and the tool answered. */
        data class Delivered(
            val response: AuthCallbackResponse,
        ) : Outcome

        /** Refused or failed with an HTTP [status] and one of [AuthRelayErrorCodes]. [message] never has the URL. */
        data class Refused(
            val status: Int,
            val code: String,
            val message: String,
        ) : Outcome

        /** Too many calls from this device. Try again after [retryAfterSeconds]. */
        data class Throttled(
            val retryAfterSeconds: Long,
        ) : Outcome
    }

    /** Counts a call by [deviceId] for flow [authId]. Returns null to go on, or the refusal to answer with. */
    fun admit(
        deviceId: String,
        authId: String,
    ): Outcome.Throttled? {
        val wait = limit.admit(deviceId) ?: return null
        audit.authCallback(deviceId, null, authId, null, null, AuthRelayErrorCodes.TOO_MANY_ATTEMPTS)
        return Outcome.Throttled(wait)
    }

    /** Records a body over the size limit, which the route then refuses with 413. */
    fun tooLarge(
        deviceId: String,
        authId: String,
    ) = audit.authCallback(deviceId, null, authId, null, null, AuthRelayErrorCodes.PAYLOAD_TOO_LARGE)

    /** Checks and sends the redirect in [body] for flow [authId], called by [deviceId] after [admit] let it in. */
    suspend fun deliver(
        deviceId: String,
        authId: String,
        body: ByteArray,
    ): Outcome {
        val step = prepare(authId, body)
        if (step is Step.Stop) {
            audited(deviceId, authId, step.flow, step.refused)
            return step.refused
        }
        step as Step.Go
        // From the claim on, nothing may stop halfway: a phone that drops its connection must not leave the flow
        // used with no outcome. The relay's own timeouts bound how long this runs.
        return withContext(NonCancellable) {
            val claimed = flows.claim(authId)
            val outcome = if (claimed is AuthFlows.Lookup.Found) send(authId, step.target) else refusedFor(claimed)
            audited(deviceId, authId, step.flow, outcome)
            outcome
        }
    }

    /** Where a callback stands after the checks: refused, or ready to claim and send. */
    private sealed interface Step {
        val flow: AuthFlows.Lookup.Found?

        class Stop(
            override val flow: AuthFlows.Lookup.Found?,
            val refused: Outcome.Refused,
        ) : Step

        class Go(
            override val flow: AuthFlows.Lookup.Found,
            val target: RelayTarget,
        ) : Step
    }

    /** Steps 3 to 5, in order. Each runs only when the one before it passed. None changes the flow. */
    private suspend fun prepare(
        authId: String,
        body: ByteArray,
    ): Step {
        val flow = flows.inspect(authId)
        if (flow !is AuthFlows.Lookup.Found) return Step.Stop(null, refusedFor(flow))
        val url = urlOf(body)
        val request = url?.let { CallbackUrlPolicy.check(it, flow.callback) }
        val port = request?.let { ports.check(flow.sessionId, flow.callback.port) }
        return when {
            url == null -> {
                Step.Stop(flow, invalidBody)
            }

            request == null -> {
                Step.Stop(flow, invalidUrl)
            }

            port !is PortCheck.Eligible -> {
                Step.Stop(flow, refusedTarget)
            }

            else -> {
                Step.Go(flow, RelayTarget(port.port.address, flow.callback.port, hostHeader(flow.callback), request))
            }
        }
    }

    /**
     * Sends the claimed flow's request and settles the flow by how it went. Whatever happens, the flow is settled:
     * a send that throws closes it as failed.
     */
    private suspend fun send(
        authId: String,
        target: RelayTarget,
    ): Outcome {
        var settled = false
        try {
            val outcome = settle(authId, relay.send(target))
            settled = true
            return outcome
        } finally {
            if (!settled) flows.finished(authId, AuthOutcome.FAILED)
        }
    }

    private suspend fun settle(
        authId: String,
        result: LoopbackRelay.Result,
    ): Outcome =
        when (result) {
            is LoopbackRelay.Result.Answered -> {
                val ok = result.status in SUCCESS_OR_REDIRECT
                flows.finished(authId, if (ok) AuthOutcome.COMPLETED else AuthOutcome.FAILED)
                Outcome.Delivered(AuthCallbackResponse(delivered = true, upstreamStatus = result.status))
            }

            LoopbackRelay.Result.NotConnected -> {
                flows.connectFailed(authId)
                unreachable
            }

            LoopbackRelay.Result.NoAnswer -> {
                flows.finished(authId, AuthOutcome.FAILED)
                unreachable
            }
        }

    private fun urlOf(body: ByteArray): String? =
        try {
            protocolJson.decodeFromString(AuthCallbackRequest.serializer(), body.toString(Charsets.UTF_8)).url
        } catch (_: SerializationException) {
            // The exception's message quotes the body, which holds the URL, so it goes nowhere.
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun refusedFor(lookup: AuthFlows.Lookup): Outcome.Refused =
        when (lookup) {
            AuthFlows.Lookup.AlreadyUsed -> alreadyUsed
            AuthFlows.Lookup.Closed -> expired
            else -> unknown
        }

    private fun audited(
        deviceId: String,
        authId: String,
        flow: AuthFlows.Lookup.Found?,
        outcome: Outcome,
    ) {
        val result =
            when (outcome) {
                is Outcome.Delivered -> "delivered:${outcome.response.upstreamStatus}"
                is Outcome.Refused -> outcome.code
                is Outcome.Throttled -> AuthRelayErrorCodes.TOO_MANY_ATTEMPTS
            }
        audit.authCallback(deviceId, flow?.sessionId, authId, flow?.provider, flow?.callback?.port, result)
    }

    private fun hostHeader(callback: CallbackSpec): String = "${callback.host}:${callback.port}"

    private companion object {
        val SUCCESS_OR_REDIRECT = 200..399

        val invalidBody =
            Outcome.Refused(
                400,
                "invalid_body",
                "The request body is missing or is not the expected JSON.",
            )
        val invalidUrl =
            Outcome.Refused(
                400,
                AuthRelayErrorCodes.INVALID_CALLBACK_URL,
                "That is not the redirect this sign-in is waiting for.",
            )
        val refusedTarget =
            Outcome.Refused(
                403,
                AuthRelayErrorCodes.CALLBACK_TARGET_REFUSED,
                "The tool waiting for this sign-in is no longer listening in its session.",
            )
        val unknown = Outcome.Refused(404, AuthRelayErrorCodes.UNKNOWN_AUTH, "There is no sign-in with this id.")
        val alreadyUsed =
            Outcome.Refused(409, AuthRelayErrorCodes.AUTH_ALREADY_USED, "This sign-in was already sent to your server.")
        val expired =
            Outcome.Refused(
                410,
                AuthRelayErrorCodes.AUTH_EXPIRED,
                "This sign-in expired, was replaced, or its session ended.",
            )
        val unreachable =
            Outcome.Refused(
                502,
                AuthRelayErrorCodes.CALLBACK_UNREACHABLE,
                "The tool waiting for this sign-in did not answer.",
            )
    }
}

/**
 * At most [perMinute] callbacks per device in any 60 seconds (ADR 0015, "Rate limit").
 *
 * @param nowMs the clock, in milliseconds.
 */
class CallbackRateLimit(
    private val perMinute: Int = DEFAULT_PER_MINUTE,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val calls = mutableMapOf<String, ArrayDeque<Long>>()

    /** Counts a call by [deviceId]. Null when it is allowed, or the seconds to wait when it is not. */
    @Synchronized
    fun admit(deviceId: String): Long? {
        val now = nowMs()
        val recent = calls.getOrPut(deviceId) { ArrayDeque() }
        while (recent.isNotEmpty() && now - recent.first() >= WINDOW_MS) recent.removeFirst()
        if (recent.size >= perMinute) {
            return ((recent.first() + WINDOW_MS - now + MS_PER_SECOND - 1) / MS_PER_SECOND).coerceAtLeast(1)
        }
        recent.addLast(now)
        return null
    }

    private companion object {
        const val DEFAULT_PER_MINUTE = 10
        const val WINDOW_MS = 60_000L
        const val MS_PER_SECOND = 1000L
    }
}
