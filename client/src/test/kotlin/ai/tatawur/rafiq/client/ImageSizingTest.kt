package ai.tatawur.rafiq.client

import kotlin.test.Test
import kotlin.test.assertEquals

/** How an image is sized and encoded on your phone before it is sent. */
class ImageSizingTest {
    @Test
    fun a_large_photo_is_scaled_to_the_cap_on_its_longest_edge_with_its_shape_kept() {
        assertEquals(PixelSize(2048, 1536), ImageSizing.fit(PixelSize(8000, 6000)))
        assertEquals(PixelSize(922, 2048), ImageSizing.fit(PixelSize(1080, 2400)))
    }

    @Test
    fun an_image_already_within_the_cap_keeps_its_size() {
        assertEquals(PixelSize(2048, 100), ImageSizing.fit(PixelSize(2048, 100)))
        assertEquals(PixelSize(640, 480), ImageSizing.fit(PixelSize(640, 480)))
    }

    @Test
    fun decoding_subsamples_as_far_as_it_can_while_staying_at_or_above_the_cap() {
        assertEquals(2, ImageSizing.sampleSize(PixelSize(8000, 6000)))
        assertEquals(1, ImageSizing.sampleSize(PixelSize(4095, 100)))
        assertEquals(2, ImageSizing.sampleSize(PixelSize(4096, 100)))
        assertEquals(1, ImageSizing.sampleSize(PixelSize(1080, 2400)))
    }

    @Test
    fun screenshots_and_transparent_images_stay_png_and_photos_become_jpeg() {
        assertEquals(ImageFormat.PNG, ImageSizing.formatFor("image/png", hasAlpha = false))
        assertEquals(ImageFormat.PNG, ImageSizing.formatFor("image/webp", hasAlpha = true))
        assertEquals(ImageFormat.JPEG, ImageSizing.formatFor("image/jpeg", hasAlpha = false))
        assertEquals(ImageFormat.JPEG, ImageSizing.formatFor(null, hasAlpha = false))
    }
}
