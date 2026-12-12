package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.bridge.sessions.SessionManager
import ai.tatawur.rafiq.bridge.uploads.ImageRefused
import ai.tatawur.rafiq.bridge.uploads.ImageUploads
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.MAX_IMAGE_BYTES
import ai.tatawur.rafiq.protocol.api.UploadedImage
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray

/**
 * `POST /sessions/{id}/images`: the body is one image's bytes, kept by [uploads] for the session's next prompt. The
 * answer is 201 with an [UploadedImage]. Behind the device token like every route, and at most [limit] uploads per
 * device. Refusals: 404 `session_not_found`, 413, 415, 429 and 507 with an [ImageErrorCodes] code. Each call leaves an
 * [audit] line with the device, the session, the size and the type, never the image.
 */
internal fun Route.imageRoutes(
    uploads: ImageUploads,
    sessions: SessionManager,
    limit: PerDeviceRateLimit,
    audit: AuditLog,
    deviceOf: (ApplicationCall) -> String,
) {
    post("/sessions/{id}/images") {
        val device = deviceOf(call)
        val sessionId = call.parameters["id"].orEmpty()
        limit.take(device)?.let { wait ->
            audit.imageUpload(device, sessionId, 0, null, ImageErrorCodes.TOO_MANY_UPLOADS)
            call.response.header(HttpHeaders.RetryAfter, wait.toString())
            call.respondImageError(
                HttpStatusCode.TooManyRequests,
                ImageErrorCodes.TOO_MANY_UPLOADS,
                "Too many images in the last minute. Wait a moment.",
            )
            return@post
        }
        if (sessions.sessions().none { it.id == sessionId }) {
            throw SessionException.NotFound("session_not_found", "No session '$sessionId'.")
        }
        val bytes = call.readImage()
        if (bytes == null) {
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: UNKNOWN_SIZE
            audit.imageUpload(device, sessionId, declared, null, ImageErrorCodes.IMAGE_TOO_LARGE)
            call.respondImageError(HttpStatusCode.PayloadTooLarge, ImageErrorCodes.IMAGE_TOO_LARGE, TOO_LARGE_MESSAGE)
            return@post
        }
        val stored =
            try {
                uploads.store(sessionId, bytes)
            } catch (refused: ImageRefused) {
                audit.imageUpload(device, sessionId, bytes.size.toLong(), null, refused.code)
                call.respondImageError(statusOf(refused.code), refused.code, refused.message.orEmpty())
                return@post
            }
        audit.imageUpload(device, sessionId, stored.sizeBytes, stored.type.mimeType, "stored")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            HttpStatusCode.Created,
            UploadedImage(stored.id, stored.type.mimeType, stored.sizeBytes, stored.expiresAtMs),
        )
    }
}

/** True for the upload route, whose body may be up to [MAX_IMAGE_BYTES] where every other route allows far less. */
internal fun isImageUpload(call: ApplicationCall): Boolean =
    call.request.httpMethod == HttpMethod.Post && IMAGE_UPLOAD_PATH.matches(call.request.path())

/** The body, or null when it is larger than [MAX_IMAGE_BYTES]. */
private suspend fun ApplicationCall.readImage(): ByteArray? {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > MAX_IMAGE_BYTES) return null
    // One byte past the cap is enough to know the body is too large, without reading the rest.
    val bytes =
        try {
            receiveChannel().readBuffer(MAX_IMAGE_BYTES + 1).readByteArray()
        } catch (_: PayloadTooLargeException) {
            null
        }
    return bytes?.takeIf { it.size <= MAX_IMAGE_BYTES }
}

private fun statusOf(code: String): HttpStatusCode =
    when (code) {
        ImageErrorCodes.IMAGE_TOO_LARGE -> HttpStatusCode.PayloadTooLarge
        ImageErrorCodes.UNSUPPORTED_IMAGE -> HttpStatusCode.UnsupportedMediaType
        ImageErrorCodes.UPLOADS_FULL -> HttpStatusCode.InsufficientStorage
        else -> HttpStatusCode.BadRequest
    }

private suspend fun ApplicationCall.respondImageError(
    status: HttpStatusCode,
    code: String,
    message: String,
) = respond(status, ApiError(ApiErrorDetail(code, message)))

private val IMAGE_UPLOAD_PATH = Regex("/sessions/[^/]+/images")
private const val UNKNOWN_SIZE = -1L
private const val TOO_LARGE_MESSAGE = "The image is larger than 10 MB."
