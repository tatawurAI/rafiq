package ai.tatawur.rafiq.client

import java.util.Base64

/**
 * The bytes of a `data:<type>;base64,<data>` URI, as image blocks in events carry them, or null for any other URI,
 * one that is not base64, or broken base64. The app never fetches a URI it cannot read this way.
 */
fun dataUriBytes(uri: String): ByteArray? {
    val comma = uri.indexOf(',')
    val base64 = uri.startsWith(DATA_PREFIX) && comma > 0 && uri.substring(0, comma).endsWith(BASE64_MARK)
    return if (base64) {
        try {
            Base64.getDecoder().decode(uri.substring(comma + 1))
        } catch (_: IllegalArgumentException) {
            null
        }
    } else {
        null
    }
}

private const val DATA_PREFIX = "data:"
private const val BASE64_MARK = ";base64"
