package ai.tatawur.rafiq.bridge.uploads

/**
 * The image types the bridge takes from your phone, each told by its first bytes. A `Content-Type` header or a file
 * name is never trusted: what the agent opens is decided by the bytes, so that is what is checked.
 */
enum class ImageType(
    val mimeType: String,
    val extension: String,
) {
    PNG("image/png", "png"),
    JPEG("image/jpeg", "jpg"),
    GIF("image/gif", "gif"),
    WEBP("image/webp", "webp"),
    ;

    companion object {
        /** The type whose signature [bytes] starts with, or null when it is none of them. */
        fun sniff(bytes: ByteArray): ImageType? =
            when {
                bytes.startsWith(PNG_SIGNATURE) -> PNG
                bytes.startsWith(JPEG_SIGNATURE) -> JPEG
                bytes.startsWith(GIF87) || bytes.startsWith(GIF89) -> GIF
                bytes.startsWith(RIFF) && bytes.startsWith(WEBP_TAG, at = WEBP_TAG_OFFSET) -> WEBP
                else -> null
            }

        /** The type whose file extension is [extension], as the bridge names its files. */
        fun ofExtension(extension: String): ImageType? = entries.firstOrNull { it.extension == extension }

        private fun ByteArray.startsWith(
            prefix: ByteArray,
            at: Int = 0,
        ): Boolean = size >= at + prefix.size && prefix.indices.all { this[at + it] == prefix[it] }

        private fun bytesOf(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        private val PNG_SIGNATURE = bytesOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val JPEG_SIGNATURE = bytesOf(0xFF, 0xD8, 0xFF)
        private val GIF87 = "GIF87a".toByteArray(Charsets.US_ASCII)
        private val GIF89 = "GIF89a".toByteArray(Charsets.US_ASCII)
        private val RIFF = "RIFF".toByteArray(Charsets.US_ASCII)
        private val WEBP_TAG = "WEBP".toByteArray(Charsets.US_ASCII)

        // RIFF, then the 4-byte chunk size, then the form type.
        private const val WEBP_TAG_OFFSET = 8
    }
}
