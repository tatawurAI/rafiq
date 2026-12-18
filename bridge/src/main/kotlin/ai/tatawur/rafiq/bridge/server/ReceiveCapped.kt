package ai.tatawur.rafiq.bridge.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray

/**
 * Reads the body, or throws [PayloadTooLargeException] after [onTooLarge] once it is longer than [limit] bytes. For
 * routes whose body is far smaller than the bridge-wide limit, so a large one is refused before it is held.
 */
internal suspend fun ApplicationCall.receiveCapped(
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
