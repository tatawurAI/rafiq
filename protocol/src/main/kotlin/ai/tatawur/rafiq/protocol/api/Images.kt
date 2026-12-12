package ai.tatawur.rafiq.protocol.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Body of the 201 answer to `POST /sessions/{id}/images`, whose request body is the image's bytes. Your server keeps
 * the file in a private folder of its own until [expiresAtMs], and the app passes [imageId] in
 * [PromptRequest.imageIds] to send it to the agent. The type comes from the bytes, never from a header: PNG, JPEG,
 * GIF and WebP are taken, anything else gets 415 with [ImageErrorCodes.UNSUPPORTED_IMAGE].
 *
 * @property imageId opaque, valid only for the session it was uploaded to.
 * @property mimeType the type your server read from the bytes, for example `image/png`.
 * @property sizeBytes the size of the file as stored.
 * @property expiresAtMs when your server deletes the file, in milliseconds since the Unix epoch.
 */
@Serializable
data class UploadedImage(
    @SerialName("image_id") val imageId: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
)

/** The largest image `POST /sessions/{id}/images` takes, in bytes. A larger one gets 413. */
const val MAX_IMAGE_BYTES = 10L * 1024 * 1024

/** The most images one prompt may carry. */
const val MAX_PROMPT_IMAGES = 4

/** Error codes of the image upload and of a prompt that names images, as [ApiErrorDetail.code]. */
object ImageErrorCodes {
    /** 413: the image is larger than [MAX_IMAGE_BYTES]. */
    const val IMAGE_TOO_LARGE = "image_too_large"

    /** 415: the bytes are not a PNG, JPEG, GIF or WebP image. */
    const val UNSUPPORTED_IMAGE = "unsupported_image"

    /** 404 on a prompt: no image with that id for this session. It may have expired. Upload it again. */
    const val UNKNOWN_IMAGE = "unknown_image"

    /** 400 on a prompt: more than [MAX_PROMPT_IMAGES] images. */
    const val TOO_MANY_IMAGES = "too_many_images"

    /** 409 on a prompt: the session's agent does not take images. */
    const val IMAGES_NOT_SUPPORTED = "images_not_supported"

    /** 429: this device uploaded too many images in the last minute. `Retry-After` says how long to wait. */
    const val TOO_MANY_UPLOADS = "too_many_uploads"

    /** 507: the uploads waiting on your server already fill the space the bridge allows for them. */
    const val UPLOADS_FULL = "uploads_full"
}
