package ai.tatawur.rafiq.bridge.agent

import java.nio.file.Path

/**
 * An image to send to the agent with a prompt: a file your phone uploaded, which the bridge has checked is a
 * [mimeType] image and is still the file that was uploaded.
 *
 * @property path the file's absolute path on your server. An agent in tmux gets the path. An agent over ACP gets
 *   [bytes].
 * @property bytes the file's contents as checked.
 */
class PromptImage(
    val path: Path,
    val mimeType: String,
    val bytes: ByteArray,
) {
    // The bytes are the image itself, which never goes to a log.
    override fun toString(): String = "PromptImage($path, $mimeType, ${bytes.size} bytes)"
}
