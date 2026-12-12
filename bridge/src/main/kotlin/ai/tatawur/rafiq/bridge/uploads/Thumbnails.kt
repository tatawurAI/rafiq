package ai.tatawur.rafiq.bridge.uploads

import ai.tatawur.rafiq.protocol.ContentBlock
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Small JPEG copies of uploaded images, for your own message in the timeline. The event log keeps them and replays
 * them to your phone, so the image there does not depend on the upload, which your server deletes after a day.
 *
 * The decoder runs on bytes from a phone, so it never decodes a picture larger than [MAX_PIXELS], and it reads a
 * large one with subsampling, which skips most of its pixels. WebP has no decoder in the JDK and gets no thumbnail.
 * Neither does anything the decoder fails on.
 */
internal object Thumbnails {
    /** The longest edge of a thumbnail, in pixels. */
    const val EDGE = 320

    /** The most pixels the bridge decodes to make a thumbnail. A larger image gets none. */
    const val MAX_PIXELS = 50_000_000L

    /**
     * A `data:` image block with a thumbnail of [bytes], or null when none can be made. The decoders throw unchecked
     * exceptions of their own on broken input, so any failure means "no thumbnail".
     */
    @Suppress("TooGenericExceptionCaught")
    fun of(
        bytes: ByteArray,
        type: ImageType,
    ): ContentBlock.Image? {
        if (type == ImageType.WEBP) return null
        return try {
            decode(bytes)?.let(::scaled)?.let(::encode)
        } catch (_: Exception) {
            null
        }
    }

    private fun decode(bytes: ByteArray): BufferedImage? =
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
            ImageIO.getImageReaders(input).asSequence().firstOrNull()?.let { reader ->
                try {
                    reader.setInput(input, true, true)
                    read(reader)
                } finally {
                    reader.dispose()
                }
            }
        }

    /** The first image, subsampled, or null when its header claims no pixels or more than [MAX_PIXELS]. */
    private fun read(reader: ImageReader): BufferedImage? {
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) return null
        // Read about twice the thumbnail's size, then scale smoothly the rest of the way.
        val step = max(1, max(width, height) / (EDGE * 2))
        val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
        return reader.read(0, param)
    }

    private fun scaled(source: BufferedImage): BufferedImage {
        val longest = max(source.width, source.height)
        val factor = if (longest > EDGE) EDGE.toDouble() / longest else 1.0
        val width = max(1, (source.width * factor).roundToInt())
        val height = max(1, (source.height * factor).roundToInt())
        val target = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = target.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            // JPEG has no transparency, so a transparent screenshot sits on white, as a viewer would show it.
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, width, height)
            graphics.drawImage(source, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return target
    }

    private fun encode(image: BufferedImage): ContentBlock.Image? {
        val out = ByteArrayOutputStream()
        if (!ImageIO.write(image, "jpeg", out)) return null
        val data = Base64.getEncoder().encodeToString(out.toByteArray())
        return ContentBlock.Image("data:$JPEG;base64,$data", JPEG)
    }

    private const val JPEG = "image/jpeg"
}
