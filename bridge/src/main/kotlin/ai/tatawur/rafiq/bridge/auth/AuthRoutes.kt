package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.MAX_AUTH_CALLBACK_BODY_BYTES
import ai.tatawur.rafiq.protocol.api.SignInRefusedError
import ai.tatawur.rafiq.protocol.api.SignInRequest
import ai.tatawur.rafiq.protocol.api.SignInStartResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray

/**
 * `POST /auth/{id}/callback`: your phone hands over the localhost redirect its sign-in browser caught, and the
 * bridge sends it to the tool on your server. Behind the device token and the host and origin checks, like every
 * route. The work is in [AuthCallbacks]. This only counts the call, reads at most [MAX_AUTH_CALLBACK_BODY_BYTES] of
 * body and writes the answer. A larger body is 413 `payload_too_large`.
 *
 * The route exists unless `RAFIQ_AUTH_RELAY=0`.
 */
fun Route.authRoutes(
    callbacks: AuthCallbacks,
    deviceOf: (ApplicationCall) -> String,
) {
    post("/auth/{id}/callback") {
        val device = deviceOf(call)
        val id = call.parameters["id"].orEmpty()
        val throttled = callbacks.admit(device, id)
        if (throttled != null) {
            call.respondOutcome(throttled)
            return@post
        }
        val body = call.receiveCapped(MAX_AUTH_CALLBACK_BODY_BYTES) { callbacks.tooLarge(device, id) }
        call.respondOutcome(callbacks.deliver(device, id, body))
    }
}

/**
 * `POST /sessions/{id}/sign-in`: a sign-in link you tapped in the session, whose `redirect_uri` is on loopback (ADR
 * 0017). The work is in [SignInStarts]. Answers 200 [SignInStartResponse], 422 [SignInRefusedError] with the reason,
 * 404 `session_not_found`, or 429 `too_many_attempts` with `Retry-After`. No answer repeats the URL.
 *
 * The route exists whenever the bridge can open sign-ins, so with `RAFIQ_AUTH_RELAY=0` it answers `relay_off`.
 */
fun Route.signInStartRoutes(
    starts: SignInStarts,
    deviceOf: (ApplicationCall) -> String,
) {
    post("/sessions/{id}/sign-in") {
        val device = deviceOf(call)
        val sessionId = call.parameters["id"].orEmpty()
        val outcome =
            starts.admit(device, sessionId) ?: starts.start(device, sessionId, call.receive<SignInRequest>().url)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        when (outcome) {
            is SignInStarts.Outcome.Started -> {
                call.respond(SignInStartResponse(outcome.authId))
            }

            is SignInStarts.Outcome.Refused -> {
                call.respond(
                    HttpStatusCode.UnprocessableEntity,
                    SignInRefusedError(
                        ApiErrorDetail(
                            AuthRelayErrorCodes.SIGN_IN_REFUSED,
                            "Your server would not start this sign-in.",
                        ),
                        outcome.refusal,
                    ),
                )
            }

            is SignInStarts.Outcome.Throttled -> {
                call.response.header(HttpHeaders.RetryAfter, outcome.retryAfterSeconds.toString())
                call.respond(
                    HttpStatusCode.TooManyRequests,
                    ApiError(
                        ApiErrorDetail(AuthRelayErrorCodes.TOO_MANY_ATTEMPTS, "Too many sign-ins. Wait a minute."),
                    ),
                )
            }

            SignInStarts.Outcome.UnknownSession -> {
                throw SessionException.NotFound("session_not_found", "No session '$sessionId'.")
            }
        }
    }
}

/** Reads the body, or throws [PayloadTooLargeException] after [onTooLarge] once it is longer than [limit] bytes. */
private suspend fun ApplicationCall.receiveCapped(
    limit: Int,
    onTooLarge: () -> Unit,
): ByteArray {
    val declared = request.contentLength()
    if (declared != null && declared > limit) {
        onTooLarge()
        throw PayloadTooLargeException(limit.toLong())
    }
    val bytes = receiveChannel().readBuffer(limit + 1L).readByteArray()
    if (bytes.size > limit) {
        onTooLarge()
        throw PayloadTooLargeException(limit.toLong())
    }
    return bytes
}

private suspend fun ApplicationCall.respondOutcome(outcome: AuthCallbacks.Outcome) {
    // A callback answer is about one sign-in at one moment. Nothing in between may keep it.
    response.header(HttpHeaders.CacheControl, "no-store")
    when (outcome) {
        is AuthCallbacks.Outcome.Delivered -> {
            respond(HttpStatusCode.OK, outcome.response)
        }

        is AuthCallbacks.Outcome.Refused -> {
            // A plain 404 answer is replaced by the bridge's "no such route" body, so this one goes as an exception.
            if (outcome.status ==
                HttpStatusCode.NotFound.value
            ) {
                throw SessionException.NotFound(outcome.code, outcome.message)
            }
            respond(HttpStatusCode.fromValue(outcome.status), ApiError(ApiErrorDetail(outcome.code, outcome.message)))
        }

        is AuthCallbacks.Outcome.Throttled -> {
            response.header(HttpHeaders.RetryAfter, outcome.retryAfterSeconds.toString())
            respond(
                HttpStatusCode.TooManyRequests,
                ApiError(
                    ApiErrorDetail(AuthRelayErrorCodes.TOO_MANY_ATTEMPTS, "Too many sign-in callbacks. Wait a minute."),
                ),
            )
        }
    }
}
