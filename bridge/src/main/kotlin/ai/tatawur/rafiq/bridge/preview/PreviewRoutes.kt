package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.PerDeviceRateLimit
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post

/**
 * `POST /previews/{id}/open`: a 60 second, single-use ticket into a preview, for the device the call authenticated
 * as, behind the device token like every route. Errors are 404 `unknown_preview`, 410 `preview_ended` and 429
 * `too_many_attempts` with `Retry-After`. Each call is audited with its outcome. The ticket is in the answer only.
 */
internal fun Route.previewRoutes(
    previews: Previews,
    limit: PerDeviceRateLimit,
    audit: AuditLog,
    deviceOf: (ApplicationCall) -> String,
) {
    post("/previews/{id}/open") {
        val device = deviceOf(call)
        val id = call.parameters["id"].orEmpty()
        limit.take(device)?.let { wait ->
            audit.preview(device, null, id, null, PreviewErrorCodes.TOO_MANY_ATTEMPTS)
            call.response.header(HttpHeaders.RetryAfter, wait.toString())
            call.respond(
                HttpStatusCode.TooManyRequests,
                ApiError(
                    ApiErrorDetail(PreviewErrorCodes.TOO_MANY_ATTEMPTS, "Too many previews opened. Wait a moment."),
                ),
            )
            return@post
        }
        when (val result = previews.open(id, device)) {
            is OpenResult.Opened -> {
                audit.preview(device, result.preview.sessionId, id, result.preview.port, "opened")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(result.response)
            }

            OpenResult.Ended -> {
                audit.preview(device, null, id, null, PreviewErrorCodes.PREVIEW_ENDED)
                call.respond(
                    HttpStatusCode.Gone,
                    ApiError(ApiErrorDetail(PreviewErrorCodes.PREVIEW_ENDED, "This preview has ended.")),
                )
            }

            OpenResult.Unknown -> {
                audit.preview(device, null, id, null, PreviewErrorCodes.UNKNOWN_PREVIEW)
                call.respond(
                    HttpStatusCode.NotFound,
                    ApiError(ApiErrorDetail(PreviewErrorCodes.UNKNOWN_PREVIEW, "There is no such preview.")),
                )
            }
        }
    }
}
