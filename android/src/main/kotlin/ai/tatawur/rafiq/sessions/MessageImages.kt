package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ImageSizing
import ai.tatawur.rafiq.client.PixelSize
import ai.tatawur.rafiq.client.dataUriBytes
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [bytes] decoded no larger than about [maxEdgePx] on its longest edge, or null while it decodes and when it is
 * not an image. Decoding runs off the main thread and skips pixels a small view does not need.
 */
@Composable
fun rememberImageBitmap(
    bytes: ByteArray?,
    maxEdgePx: Int,
): ImageBitmap? = rememberDecoded(bytes, maxEdgePx) { bytes }

/** Like [rememberImageBitmap], with the bytes read by [load] off the main thread too, once per [key]. */
@Composable
private fun rememberDecoded(
    key: Any?,
    maxEdgePx: Int,
    load: () -> ByteArray?,
): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, key, maxEdgePx) {
        value = withContext(Dispatchers.Default) { load()?.let { decodeBounded(it, maxEdgePx) } }
    }
    return bitmap
}

private fun decodeBounded(
    bytes: ByteArray,
    maxEdgePx: Int,
): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val options =
        BitmapFactory.Options().apply {
            inSampleSize = ImageSizing.sampleSize(PixelSize(bounds.outWidth, bounds.outHeight), maxEdgePx)
        }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}

/**
 * An image in a message, such as the thumbnail of one you sent, drawn at most [RafiqTheme.spacing]'s
 * `messageImageMax` on a side. Only a `data:` image is drawn: the app fetches nothing from a message. Anything else,
 * or an image that does not decode, shows as a short line saying there is an image.
 */
@Composable
fun MessageImage(
    block: ContentBlock.Image,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    val description =
        block.altText?.let { stringResource(R.string.image_placeholder, it) }
            ?: stringResource(R.string.image_placeholder_no_alt)
    val bitmap = rememberDecoded(block.uri, MESSAGE_IMAGE_EDGE_PX) { dataUriBytes(block.uri) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = description,
            modifier =
                modifier
                    .widthIn(max = spacing.messageImageMax)
                    .heightIn(max = spacing.messageImageMax)
                    .clip(MaterialTheme.shapes.small),
            contentScale = ContentScale.Fit,
        )
    } else {
        Text(
            text = description,
            modifier = modifier,
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.textMuted,
        )
    }
}

/** Enough pixels for [RafiqTheme.spacing]'s `messageImageMax` on a dense screen. */
private const val MESSAGE_IMAGE_EDGE_PX = 1024

/** The composer's image controls, with the photo picker, which needs no storage permission, behind the button. */
@Composable
internal fun rememberImageControl(
    onAttach: (uri: String) -> Unit,
    onRemove: () -> Unit,
): ImageControl {
    val latestAttach by rememberUpdatedState(onAttach)
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            uri?.let { latestAttach(it.toString()) }
        }
    return remember(picker, onRemove) {
        ImageControl(
            onPick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onPasted = { latestAttach(it) },
            onRemove = onRemove,
        )
    }
}
