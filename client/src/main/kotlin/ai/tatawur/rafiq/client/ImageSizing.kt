package ai.tatawur.rafiq.client

import kotlin.math.max
import kotlin.math.roundToInt

/** A picture's size in pixels. */
data class PixelSize(
    val width: Int,
    val height: Int,
)

/** What the app re-encodes an image as before it goes to your server. */
enum class ImageFormat(
    val mimeType: String,
) {
    PNG("image/png"),
    JPEG("image/jpeg"),
}

/**
 * How the app prepares an image you paste or pick before it leaves your phone. It is decoded and encoded again,
 * which drops EXIF data such as the place a photo was taken, and its longest edge is capped at [MAX_EDGE]. Claude
 * scales images down to about this size anyway, so a larger one only costs upload time.
 */
object ImageSizing {
    /** The longest edge of an image sent to your server, in pixels. */
    const val MAX_EDGE = 2048

    /**
     * The most bytes a PNG may take before the app sends a JPEG of it instead. Screenshots stay sharp PNGs, and a
     * photo that happens to be a PNG does not grow past what an agent accepts.
     */
    const val PNG_BUDGET_BYTES = 4 * 1024 * 1024

    /** The JPEG quality, out of 100. */
    const val JPEG_QUALITY = 90

    /** [source] scaled down to fit [maxEdge], keeping its shape. A smaller image keeps its size. */
    fun fit(
        source: PixelSize,
        maxEdge: Int = MAX_EDGE,
    ): PixelSize {
        val longest = max(source.width, source.height)
        if (longest <= maxEdge || longest <= 0) return source
        val factor = maxEdge.toDouble() / longest
        return PixelSize(
            max(1, (source.width * factor).roundToInt()),
            max(1, (source.height * factor).roundToInt()),
        )
    }

    /**
     * The largest power of two to subsample by while decoding, so that the decoded image is still at least [target]
     * on its longest edge. Decoding a 48 megapixel photo whole would need about 200 MB.
     */
    fun sampleSize(
        source: PixelSize,
        target: Int = MAX_EDGE,
    ): Int {
        val longest = max(source.width, source.height)
        var sample = 1
        while (longest / (sample * 2) >= target) sample *= 2
        return sample
    }

    /**
     * The format to encode in first. Screenshots, which are PNGs, and anything with transparency stay PNG, so text
     * stays sharp. Photos become JPEG.
     */
    fun formatFor(
        sourceMimeType: String?,
        hasAlpha: Boolean,
    ): ImageFormat = if (hasAlpha || sourceMimeType == ImageFormat.PNG.mimeType) ImageFormat.PNG else ImageFormat.JPEG
}
