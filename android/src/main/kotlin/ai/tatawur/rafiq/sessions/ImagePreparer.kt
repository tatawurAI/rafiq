package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ImageFormat
import ai.tatawur.rafiq.client.ImageSizing
import ai.tatawur.rafiq.client.PixelSize
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * An image ready to send to your server. It was decoded and encoded again on your phone, so it carries no EXIF
 * data, such as where a photo was taken, and its longest edge is at most [ImageSizing.MAX_EDGE].
 *
 * @property mimeType `image/png` or `image/jpeg`.
 */
class PreparedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val size: PixelSize,
) {
    override fun toString(): String = "PreparedImage($mimeType, ${size.width}x${size.height}, ${bytes.size} bytes)"
}

/** Turns an image the photo picker or the clipboard handed over, by its content URI, into a [PreparedImage]. */
fun interface ImagePreparer {
    /** The prepared image, or null when the URI cannot be read as an image. */
    suspend fun prepare(uri: String): PreparedImage?
}

/**
 * [ImagePreparer] through the platform decoder. It decodes straight to the capped size, turns the picture upright
 * as its EXIF orientation says, and encodes it as [ImageSizing.formatFor] picks. A PNG over
 * [ImageSizing.PNG_BUDGET_BYTES] is sent as a JPEG instead, on white where it was transparent.
 */
class DecoderImagePreparer(
    private val resolver: ContentResolver,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ImagePreparer {
    override suspend fun prepare(uri: String): PreparedImage? =
        withContext(dispatcher) {
            try {
                var sourceType: String? = null
                val bitmap =
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri.toUri())) { decoder, info, _ ->
                        sourceType = info.mimeType
                        val target = ImageSizing.fit(PixelSize(info.size.width, info.size.height))
                        decoder.setTargetSize(target.width, target.height)
                        // A software bitmap, because a hardware one cannot be compressed.
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                encode(bitmap, ImageSizing.formatFor(sourceType, bitmap.hasAlpha()))
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                // The grant to read a pasted image can lapse before it is read.
                null
            }
        }

    private fun encode(
        bitmap: Bitmap,
        format: ImageFormat,
    ): PreparedImage {
        val size = PixelSize(bitmap.width, bitmap.height)
        if (format == ImageFormat.PNG) {
            val png = compress(bitmap, Bitmap.CompressFormat.PNG, PNG_QUALITY)
            if (png.size <= ImageSizing.PNG_BUDGET_BYTES) return PreparedImage(png, ImageFormat.PNG.mimeType, size)
        }
        val opaque = if (bitmap.hasAlpha()) onWhite(bitmap) else bitmap
        val jpeg = compress(opaque, Bitmap.CompressFormat.JPEG, ImageSizing.JPEG_QUALITY)
        return PreparedImage(jpeg, ImageFormat.JPEG.mimeType, size)
    }

    private fun compress(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int,
    ): ByteArray = ByteArrayOutputStream().also { bitmap.compress(format, quality, it) }.toByteArray()

    /** JPEG has no transparency, so a transparent area would turn black. */
    private fun onWhite(bitmap: Bitmap): Bitmap {
        val opaque = createBitmap(bitmap.width, bitmap.height)
        Canvas(opaque).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        return opaque
    }

    private companion object {
        // PNG is lossless; the quality is ignored.
        const val PNG_QUALITY = 100
    }
}
