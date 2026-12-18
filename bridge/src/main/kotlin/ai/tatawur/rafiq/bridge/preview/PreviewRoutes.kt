package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.PerDeviceRateLimit
import ai.tatawur.rafiq.bridge.server.receiveCapped
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewOpenRequest
import ai.tatawur.rafiq.protocol.api.PreviewPath
import ai.tatawur.rafiq.protocol.api.SlotsBusyError
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException

/**
 * The preview routes, behind the device token like every route. Every call leaves a `Preview:` audit line with its
 * outcome. No ticket is ever logged.
 *
 * - `POST /previews/{id}/open`: a 60 second, single-use ticket into a preview, for the device the call authenticated
 *   as. An optional [PreviewOpenRequest] body names the path to land on, checked by [PreviewPath]; an empty body,
 *   `{}` or a null path lands on `/`. Errors are 400 `invalid_preview_path`, 404 `unknown_preview`, 410
 *   `preview_ended`, 413 `payload_too_large` past [MAX_OPEN_BODY_BYTES] and 429 `too_many_attempts` with
 *   `Retry-After`. The ticket is in the answer only, and neither the path nor the ticket is audited or logged.
 * - `POST /sessions/{id}/ports/{port}/preview`: claims a slot for a port of the session (ADR 0017). The port is
 *   checked again now. 200 [PortPreviewResponse], also when the port already has a preview; 404 `port_not_eligible`
 *   when the port is not the session's, or is never offered; 409 [SlotsBusyError] listing every preview that holds a
 *   slot, none of which is closed; 429 `too_many_attempts` past [portLimit].
 * - `POST /previews/{id}/close`: ends a preview now and frees its slot. 204, also for one that already ended; 404
 *   `unknown_preview` for an id the bridge never had; 429 `too_many_attempts` past [closeLimit].
 *
 * @param limit the open route's calls per device.
 * @param portLimit the port route's calls per device, so a flood of Open taps cannot churn slots.
 * @param closeLimit the close route's calls per device.
 */
@Suppress("LongParameterList") // Two limits, the audit and the device of a call, each passed in so tests set them.
internal fun Route.previewRoutes(
    previews: Previews,
    limit: PerDeviceRateLimit,
    portLimit: PerDeviceRateLimit,
    closeLimit: PerDeviceRateLimit,
    audit: AuditLog,
    deviceOf: (ApplicationCall) -> String,
) {
    openRoute(previews, limit, audit, deviceOf)
    portRoute(previews, portLimit, audit, deviceOf)
    post("/previews/{id}/close") {
        val device = deviceOf(call)
        val id = call.parameters["id"].orEmpty()
        closeLimit.take(device)?.let { wait ->
            audit.preview(device, null, id, null, PreviewErrorCodes.TOO_MANY_ATTEMPTS)
            call.response.header(HttpHeaders.RetryAfter, wait.toString())
            call.respond(
                HttpStatusCode.TooManyRequests,
                ApiError(
                    ApiErrorDetail(PreviewErrorCodes.TOO_MANY_ATTEMPTS, "Too many previews closed. Wait a moment."),
                ),
            )
            return@post
        }
        val found = previews.registry.lookup(id)
        if (found == PreviewLookup.Unknown) {
            audit.preview(device, null, id, null, PreviewErrorCodes.UNKNOWN_PREVIEW)
            throw SessionException.NotFound(PreviewErrorCodes.UNKNOWN_PREVIEW, "There is no such preview.")
        }
        // An ended preview is already closed, so closing it again is not an error.
        previews.close(id)
        val preview = (found as? PreviewLookup.Open)?.preview
        audit.preview(device, preview?.sessionId, id, preview?.port, "closed")
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.openRoute(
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
        val body = call.receiveCapped(MAX_OPEN_BODY_BYTES) { audit.preview(device, null, id, null, TOO_LARGE) }
        val landing = PreviewPath.accept(requestedPath(body))
        if (landing == null) {
            audit.preview(device, null, id, null, PreviewErrorCodes.INVALID_PREVIEW_PATH)
            call.respond(
                HttpStatusCode.BadRequest,
                ApiError(
                    ApiErrorDetail(
                        PreviewErrorCodes.INVALID_PREVIEW_PATH,
                        "Send a path on the preview itself, starting with one slash.",
                    ),
                ),
            )
            return@post
        }
        when (val result = previews.open(id, device, landing)) {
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
                // A plain 404 answer gets the bridge's "no such route" body, so this one goes as an exception.
                throw SessionException.NotFound(PreviewErrorCodes.UNKNOWN_PREVIEW, "There is no such preview.")
            }
        }
    }
}

private fun Route.portRoute(
    previews: Previews,
    limit: PerDeviceRateLimit,
    audit: AuditLog,
    deviceOf: (ApplicationCall) -> String,
) {
    post("/sessions/{id}/ports/{port}/preview") {
        val device = deviceOf(call)
        val sessionId = call.parameters["id"].orEmpty()
        val port = call.parameters["port"]?.toIntOrNull()
        limit.take(device)?.let { wait ->
            audit.preview(device, sessionId, NO_PREVIEW, port, PreviewErrorCodes.TOO_MANY_ATTEMPTS)
            call.response.header(HttpHeaders.RetryAfter, wait.toString())
            call.respond(
                HttpStatusCode.TooManyRequests,
                ApiError(ApiErrorDetail(PreviewErrorCodes.TOO_MANY_ATTEMPTS, "Too many ports opened. Wait a moment.")),
            )
            return@post
        }
        val result = port?.let { previews.request(sessionId, it) } ?: PortRequest.NotEligible
        call.response.header(HttpHeaders.CacheControl, "no-store")
        when (result) {
            is PortRequest.Opened -> {
                val preview = result.preview
                audit.preview(device, sessionId, preview.id, preview.port, "claimed")
                call.respond(PortPreviewResponse(preview.id, "${preview.origin}/", preview.label, preview.port))
            }

            is PortRequest.SlotsBusy -> {
                audit.preview(device, sessionId, NO_PREVIEW, port, PreviewErrorCodes.SLOTS_BUSY)
                val busy =
                    result.previews.map {
                        BusyPreview(it.id, it.sessionId, it.port, it.label, previews.lastUsedAt(it))
                    }
                call.respond(
                    HttpStatusCode.Conflict,
                    SlotsBusyError(
                        ApiErrorDetail(PreviewErrorCodes.SLOTS_BUSY, "Every preview slot is in use. Close one first."),
                        busy,
                    ),
                )
            }

            PortRequest.NotEligible -> {
                audit.preview(device, sessionId, NO_PREVIEW, port, PreviewErrorCodes.PORT_NOT_ELIGIBLE)
                throw SessionException.NotFound(
                    PreviewErrorCodes.PORT_NOT_ELIGIBLE,
                    "No process of this session listens on that port now.",
                )
            }
        }
    }
}

/**
 * The path an open request's body names. An empty body means none, so an app that sends no body keeps working. A
 * body that is not a [PreviewOpenRequest] gives a path [PreviewPath] refuses.
 */
private fun requestedPath(body: ByteArray): String? {
    val text = body.toString(Charsets.UTF_8)
    if (text.isBlank()) return null
    return try {
        protocolJson.decodeFromString(PreviewOpenRequest.serializer(), text).path
    } catch (_: SerializationException) {
        UNREADABLE
    } catch (_: IllegalArgumentException) {
        UNREADABLE
    }
}

/** Stands in for the path of a body that could not be read. It does not start with a slash, so it is refused. */
private const val UNREADABLE = ""

/** The largest open body: a path of [PreviewPath.MAX_CHARS] characters, JSON-escaped, fits with room to spare. */
internal const val MAX_OPEN_BODY_BYTES = 16 * 1024

/** The outcome audited for a body over [MAX_OPEN_BODY_BYTES]. */
private const val TOO_LARGE = "payload_too_large"

/** The preview id in an audit line for a call that has none. */
private const val NO_PREVIEW = "none"
