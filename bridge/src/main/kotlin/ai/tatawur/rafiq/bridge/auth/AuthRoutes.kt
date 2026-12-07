package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.MAX_AUTH_CALLBACK_BODY_BYTES
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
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
    val bytes = receiveChannel().readRemaining(limit + 1L).readByteArray()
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
