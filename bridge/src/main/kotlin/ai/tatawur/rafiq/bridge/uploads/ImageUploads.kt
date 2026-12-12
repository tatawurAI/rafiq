package ai.tatawur.rafiq.bridge.uploads

import ai.tatawur.rafiq.bridge.agent.PromptImage
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.MAX_IMAGE_BYTES
import ai.tatawur.rafiq.protocol.api.MAX_PROMPT_IMAGES
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Images your phone uploads for a session's next prompt, kept as files in a private folder until they expire.
 *
 * The folder is not the bridge's data folder on purpose. The hook installer denies the agent reads of the data
 * folder, and an agent in tmux has to open the file itself. The folder is created with mode 0700 and each file with
 * 0600, under a random name with the extension of its type. A file is deleted [ttl] after it was written: by a sweep
 * when the bridge starts, by [startSweeping] while it runs, and before each upload.
 *
 * Which session an image belongs to is kept in memory only, so after a restart an earlier id is unknown and the app
 * uploads the image again. Its file stays until it expires, since a message typed into a pane may name it.
 *
 * @param dir the folder, from [defaultDir] in the bridge.
 * @param maxTotalBytes the most bytes of uploads kept at once. An upload that would pass it is refused.
 * @param nowMs the clock, in milliseconds since the Unix epoch.
 * @param thumbnail makes the small copy your own message shows, or null when it cannot.
 */
class ImageUploads(
    private val dir: Path,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val ttl: Duration = 24.hours,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val thumbnail: (ByteArray, ImageType) -> ContentBlock.Image? = Thumbnails::of,
) {
    private val lock = Mutex()
    private val images = HashMap<String, Upload>()
    private val random = SecureRandom()

    /** One upload. [sha256] is checked again before the file is sent, so a file swapped since is refused. */
    private class Upload(
        val stored: StoredImage,
        val sha256: ByteArray,
    )

    /**
     * Creates the folder with mode 0700, or sets that mode on the folder that is there, and deletes expired files.
     * Called once at start.
     *
     * @throws IllegalStateException when the path is a symlink or not a folder, which fails the start.
     */
    suspend fun prepare() {
        withContext(ioDispatcher) {
            check(!Files.isSymbolicLink(dir)) { "The upload folder $dir is a symlink. Remove it and start again." }
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                dir.parent?.let { Files.createDirectories(it) }
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(FOLDER_MODE))
            }
            check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) { "The upload folder $dir is not a folder." }
            Files.setPosixFilePermissions(dir, FOLDER_MODE)
        }
        sweep()
    }

    /**
     * Keeps [bytes] for [sessionId] and returns what was stored.
     *
     * @throws ImageRefused with [ImageErrorCodes.IMAGE_TOO_LARGE], [ImageErrorCodes.UNSUPPORTED_IMAGE] or
     *   [ImageErrorCodes.UPLOADS_FULL].
     */
    suspend fun store(
        sessionId: String,
        bytes: ByteArray,
    ): StoredImage {
        val type = typeOf(bytes)
        sweep()
        // Made before the lock: decoding is the slow part, and the thumbnail is of these bytes whatever happens.
        val small = withContext(ioDispatcher) { thumbnailOrNull(bytes, type) }
        return lock.withLock {
            if (images.values.sumOf { it.stored.sizeBytes } + bytes.size > maxTotalBytes) {
                throw ImageRefused(
                    ImageErrorCodes.UPLOADS_FULL,
                    "Your server already holds as many uploads as it allows. Try again later.",
                )
            }
            val id = newId()
            val path = dir.resolve("$id.${type.extension}")
            withContext(ioDispatcher) { write(path, bytes) }
            val stored =
                StoredImage(id, sessionId, path, type, bytes.size.toLong(), nowMs() + ttl.inWholeMilliseconds, small)
            images[id] = Upload(stored, sha256(bytes))
            stored
        }
    }

    /**
     * The thumbnail, or null when it cannot be made. A runtime without `javax.imageio` fails with a
     * [LinkageError], not an exception; that must cost the thumbnail only, never the upload.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun thumbnailOrNull(
        bytes: ByteArray,
        type: ImageType,
    ): ContentBlock.Image? =
        try {
            thumbnail(bytes, type)
        } catch (failure: Exception) {
            logger.warn("No thumbnail for an uploaded image: {}", failure.toString())
            null
        } catch (failure: LinkageError) {
            logger.warn("No thumbnail for an uploaded image: {}", failure.toString())
            null
        }

    /**
     * The images [ids] names, in order, read back and checked, for a prompt to [sessionId].
     *
     * @throws SessionException.Invalid with [ImageErrorCodes.TOO_MANY_IMAGES] for more than [MAX_PROMPT_IMAGES].
     * @throws SessionException.NotFound with [ImageErrorCodes.UNKNOWN_IMAGE] for an id that is unknown, expired, of
     *   another session, or whose file is gone or is no longer the file that was uploaded.
     */
    suspend fun resolve(
        sessionId: String,
        ids: List<String>,
    ): List<ResolvedImage> {
        if (ids.size > MAX_PROMPT_IMAGES) {
            throw SessionException.Invalid(
                ImageErrorCodes.TOO_MANY_IMAGES,
                "A prompt can carry at most $MAX_PROMPT_IMAGES images.",
            )
        }
        val now = nowMs()
        val uploads =
            lock.withLock {
                ids.map { id -> images[id]?.takeIf { it.stored.sessionId == sessionId && it.stored.expiresAtMs > now } }
            }
        return uploads.map { upload ->
            val bytes = upload?.let { withContext(ioDispatcher) { readUnchanged(it) } } ?: throw unknownImage()
            val stored = upload.stored
            ResolvedImage(stored, PromptImage(stored.path, stored.type.mimeType, bytes))
        }
    }

    /** Deletes every expired upload, known or left by an earlier run. Returns how many files went. */
    suspend fun sweep(): Int {
        val now = nowMs()
        lock.withLock { images.values.removeAll { it.stored.expiresAtMs <= now } }
        return withContext(ioDispatcher) { deleteExpired(now) }
    }

    /** Sweeps every [every] until [scope] ends, so files go on time with no uploads coming in. */
    fun startSweeping(
        scope: CoroutineScope,
        every: Duration = SWEEP_EVERY,
    ): Job =
        scope.launch {
            while (isActive) {
                delay(every)
                try {
                    sweep()
                } catch (e: IOException) {
                    logger.warn("Could not sweep the upload folder: {}", e.message)
                }
            }
        }

    /** The file's bytes when it is still a plain file with the uploaded contents, otherwise null. */
    private fun readUnchanged(upload: Upload): ByteArray? {
        val path = upload.stored.path
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        val bytes =
            try {
                Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_IMAGE_BYTES.toInt() + 1)
                }
            } catch (_: IOException) {
                null
            }
        return bytes?.takeIf { MessageDigest.isEqual(sha256(it), upload.sha256) }
    }

    private fun deleteExpired(now: Long): Int {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return 0
        var deleted = 0
        Files.newDirectoryStream(dir).use { entries ->
            for (entry in entries) {
                val written = entry.takeIf { UPLOAD_NAME.matches(it.fileName.toString()) }?.let(::writtenAt)
                if (written != null && now - written >= ttl.inWholeMilliseconds &&
                    Files.deleteIfExists(entry)
                ) {
                    deleted++
                }
            }
        }
        return deleted
    }

    private fun newId(): String {
        val bytes = ByteArray(ID_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun unknownImage() =
        SessionException.NotFound(
            ImageErrorCodes.UNKNOWN_IMAGE,
            "That image is not on your server any more. Attach it again.",
        )

    companion object {
        /**
         * Uploads in [dir], created or tightened, its expired files deleted, and a sweep that keeps deleting them
         * while [scope] runs. Blocks for the first sweep, so it is for the bridge's start.
         *
         * @throws IllegalStateException when [dir] is a symbolic link or not a folder.
         */
        fun start(
            dir: Path,
            scope: CoroutineScope,
        ): ImageUploads {
            val uploads = ImageUploads(dir)
            runBlocking { uploads.prepare() }
            uploads.startSweeping(scope)
            return uploads
        }

        /** The most bytes of uploads kept at once: 512 MiB. */
        const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

        /** How often a running bridge looks for expired uploads. */
        val SWEEP_EVERY = 1.hours

        /**
         * `$XDG_CACHE_HOME/rafiq/uploads` when that variable is an absolute path, otherwise `~/.cache/rafiq/uploads`.
         */
        fun defaultDir(
            environment: Map<String, String>,
            home: Path,
        ): Path {
            val cache =
                environment["XDG_CACHE_HOME"]
                    ?.takeIf { it.isNotBlank() }
                    ?.let(
                        Path::of,
                    )?.takeIf(Path::isAbsolute)
            return (cache ?: home.resolve(".cache")).resolve("rafiq").resolve("uploads")
        }

        private const val ID_BYTES = 16
        private val FOLDER_MODE = PosixFilePermissions.fromString("rwx------")
        private val UPLOAD_NAME = Regex("[0-9a-f]{32}\\.(png|jpg|gif|webp)")
        private val logger = LoggerFactory.getLogger(ImageUploads::class.java)

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/**
 * An uploaded image as the bridge keeps it.
 *
 * @property id the opaque id the app sends back in a prompt.
 * @property expiresAtMs when the file is deleted, in milliseconds since the Unix epoch.
 * @property thumbnail the small copy your own message shows, or null when none could be made.
 */
data class StoredImage(
    val id: String,
    val sessionId: String,
    val path: Path,
    val type: ImageType,
    val sizeBytes: Long,
    val expiresAtMs: Long,
    val thumbnail: ContentBlock.Image?,
) {
    /** What your own message shows for this image: its thumbnail, or a line saying an image was attached. */
    val messageBlock: ContentBlock
        get() = thumbnail ?: ContentBlock.Text(IMAGE_ATTACHED)

    private companion object {
        const val IMAGE_ATTACHED = "[Image attached]"
    }
}

/** An image ready to go with a prompt: how your message shows it, and what the agent gets. */
class ResolvedImage(
    val stored: StoredImage,
    val image: PromptImage,
)

/**
 * Your message as the timeline shows it: each image's [StoredImage.messageBlock], then [text] unless it is blank.
 * The agent gets the images themselves.
 */
fun userContent(
    text: String,
    attached: List<ResolvedImage>,
): List<ContentBlock> =
    attached.map { it.stored.messageBlock } + listOfNotNull(text.takeIf { it.isNotBlank() }?.let(ContentBlock::Text))

/** An upload the bridge would not keep. [code] is one of [ImageErrorCodes]. */
class ImageRefused(
    val code: String,
    message: String,
) : Exception(message)

/** The type of [bytes], checked by their first bytes. Throws [ImageRefused] for too many bytes or no image. */
private fun typeOf(bytes: ByteArray): ImageType {
    val refusal =
        when {
            bytes.size > MAX_IMAGE_BYTES -> {
                ImageRefused(
                    ImageErrorCodes.IMAGE_TOO_LARGE,
                    "The image is larger than ${MAX_IMAGE_BYTES / MIB} MB.",
                )
            }

            else -> {
                ImageRefused(ImageErrorCodes.UNSUPPORTED_IMAGE, "Only PNG, JPEG, GIF and WebP images are taken.")
            }
        }
    return ImageType.sniff(bytes).takeIf { bytes.size <= MAX_IMAGE_BYTES } ?: throw refusal
}

private fun write(
    path: Path,
    bytes: ByteArray,
) {
    val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    Files.newByteChannel(path, options, PosixFilePermissions.asFileAttribute(FILE_MODE)).use { channel ->
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
    }
    // The mode given at creation is narrowed by the umask, never widened, but set it plainly anyway.
    Files.setPosixFilePermissions(path, FILE_MODE)
}

/** When [entry] was last written, or null when it went in the meantime. */
private fun writtenAt(entry: Path): Long? =
    try {
        Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis()
    } catch (_: NoSuchFileException) {
        null
    }

private const val MIB = 1024 * 1024
private val FILE_MODE = PosixFilePermissions.fromString("rw-------")
