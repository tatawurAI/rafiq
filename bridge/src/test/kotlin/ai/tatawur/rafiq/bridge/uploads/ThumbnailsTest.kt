package ai.tatawur.rafiq.bridge.uploads

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The thumbnail your own message shows, and the decoder's guard against images from a phone that are too big. */
class ThumbnailsTest {
    @Test
    fun a_screenshot_becomes_a_small_jpeg_with_its_shape_kept() {
        val screenshot = BufferedImage(1080, 2400, BufferedImage.TYPE_INT_ARGB)

        val block = assertNotNull(Thumbnails.of(encode(screenshot, "png"), ImageType.PNG))

        val prefix = "data:image/jpeg;base64,"
        assertEquals("image/jpeg", block.mimeType)
        val thumbnail = ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(block.uri.removePrefix(prefix))))
        assertEquals(Thumbnails.EDGE, thumbnail.height)
        assertEquals(144, thumbnail.width)
    }

    @Test
    fun a_picture_that_claims_more_pixels_than_the_limit_is_not_decoded() {
        // A valid PNG header for 100000 by 100000 pixels with no pixel data: decoding it would need 40 GB.
        assertNull(Thumbnails.of(pngHeader(100_000, 100_000), ImageType.PNG))
    }

    @Test
    fun broken_bytes_and_webp_get_no_thumbnail() {
        assertNull(Thumbnails.of(pngHeader(10, 10).copyOf(20), ImageType.PNG))
        assertNull(Thumbnails.of("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(), ImageType.WEBP))
    }

    private fun encode(
        image: BufferedImage,
        format: String,
    ): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun pngHeader(
        width: Int,
        height: Int,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(13)
                .putInt(width)
                .putInt(height)
                .put(byteArrayOf(8, 2, 0, 0, 0))
                .array()
        val type = "IHDR".toByteArray()
        val crc = CRC32().apply { update(type + header) }.value.toInt()
        val chunk =
            ByteBuffer
                .allocate(4 + 4 + 13 + 4)
                .putInt(13)
                .put(type)
                .put(header)
                .putInt(crc)
                .array()
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return signature + chunk
    }
}
