package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.projects.realPathOrNull
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.MAX_FILE_BYTES
import ai.tatawur.rafiq.protocol.api.MAX_FILE_ENTRIES
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `GET /files` and `GET /files/content`: read-only views of a session's project folder for the app's file browser
 * and whole-file view. Every path goes through [ProjectFolder], so nothing outside the folder or inside `.git`
 * is listed or read, and files named like secrets are listed but never read (see [SecretNames]).
 *
 * @param scope which session folders may be read.
 * @param readTimeout how long one file read may take before the request gets [FileErrorCodes.READ_TIMED_OUT].
 * @param beforeOpen runs after a file passed its checks and before it is opened. Tests use it to change the file
 *   in between, as a process on your server could.
 * @param ioDispatcher runs the file system calls.
 */
class ProjectFileBrowser(
    private val scope: FileScope = FileScope(),
    readTimeout: Duration = 5.seconds,
    private val beforeOpen: (Path) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val reader = BoundedReader(timeout = readTimeout)

    /**
     * One page of the entries in the folder at [path], relative to [projectPath], sorted by name. [after] is the
     * cursor of the page before, or null for the first page.
     */
    suspend fun list(
        projectPath: String,
        path: String,
        after: String?,
    ): FileListing =
        withContext(ioDispatcher) {
            val project = scope.folder(projectPath)
            val requested = project.request(path)
            val folder = project.resolve(requested)
            if (!Files.isDirectory(folder)) {
                throw SessionException.Invalid(FileErrorCodes.NOT_A_FOLDER, "That path is not a folder.")
            }
            page(project, folder, requested.relative, after)
        }

    /** The file at [path], relative to [projectPath], as text. */
    suspend fun read(
        projectPath: String,
        path: String,
    ): FileContent =
        withContext(ioDispatcher) {
            val project = scope.folder(projectPath)
            val requested = project.request(path)
            // The name asked for and the name a link leads to are both checked, so `notes.txt -> .env` is refused.
            if (SecretNames.isWithheld(requested.name)) throw withheld()
            val file = project.resolve(requested)
            if (SecretNames.isWithheld(file.fileName.toString())) throw withheld()
            // Only a regular file: a pipe or a device could block the read or never end.
            if (!Files.isRegularFile(file)) {
                throw SessionException.Invalid(FileErrorCodes.NOT_A_FILE, "That path is not a file.")
            }
            readText(project, file, requested.relative)
        }

    private fun page(
        project: ProjectFolder,
        folder: Path,
        relative: String,
        after: String?,
    ): FileListing {
        val scanned =
            try {
                Files.newDirectoryStream(folder).use { it.asSequence().take(MAX_SCANNED_ENTRIES + 1).toList() }
            } catch (_: IOException) {
                throw notFound()
            } catch (_: DirectoryIteratorException) {
                throw notFound()
            }
        val names =
            scanned
                .take(MAX_SCANNED_ENTRIES)
                .mapNotNull { it.fileName?.toString() }
                .filter { it != ProjectFolder.GIT_FOLDER }
                .filter { after == null || it > after }
                .sorted()
        val shown = names.take(MAX_FILE_ENTRIES)
        return FileListing(
            path = relative,
            entries = shown.map { entry(project, folder.resolve(it)) },
            nextCursor = shown.lastOrNull()?.takeIf { names.size > shown.size },
            truncated = scanned.size > MAX_SCANNED_ENTRIES,
        )
    }

    private fun entry(
        project: ProjectFolder,
        path: Path,
    ): FileEntry {
        val name = path.fileName.toString()
        val own = attributesOrNull(path, LinkOption.NOFOLLOW_LINKS)
        val target = if (own?.isSymbolicLink == true) project.followInside(path) else path
        // A link that leads out of the project, into .git or nowhere shows as OTHER and cannot be opened.
        val attributes = target?.let { if (it == path) own else attributesOrNull(it) }
        val withheld =
            SecretNames.isWithheld(name) || target?.let { SecretNames.isWithheld(it.fileName.toString()) } == true
        return entryFor(name, attributes, link = own?.isSymbolicLink == true, withheld = withheld)
    }

    private fun entryFor(
        name: String,
        attributes: BasicFileAttributes?,
        link: Boolean,
        withheld: Boolean,
    ): FileEntry =
        when {
            attributes == null -> FileEntry(name, FileKind.OTHER, link = link)
            attributes.isDirectory -> FileEntry(name, FileKind.FOLDER, link = link)
            attributes.isRegularFile -> FileEntry(name, FileKind.FILE, attributes.size(), link, withheld)
            else -> FileEntry(name, FileKind.OTHER, link = link)
        }

    private fun readText(
        project: ProjectFolder,
        file: Path,
        relative: String,
    ): FileContent {
        val checked = attributesOrNull(file, LinkOption.NOFOLLOW_LINKS) ?: throw notFound()
        val bytes = readBytes(project, file, checked)
        val size = maxOf(checked.size(), bytes.size.toLong())
        if (looksBinary(bytes)) return FileContent(relative, size, binary = true)
        val truncated = bytes.size > MAX_FILE_BYTES
        val kept = if (truncated) bytes.copyOf(cutPoint(bytes, MAX_FILE_BYTES)) else bytes
        return FileContent(relative, size, text = kept.toString(Charsets.UTF_8), truncated = truncated)
    }

    /** At most [MAX_FILE_BYTES] and one more of [file], which passed its checks as [checked]. */
    private fun readBytes(
        project: ProjectFolder,
        file: Path,
        checked: BasicFileAttributes,
    ): ByteArray {
        val read =
            reader.read {
                beforeOpen(file)
                try {
                    // NOFOLLOW_LINKS: the path is already real, so a link here was swapped in after the check.
                    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
                        // Checked again once open: still the same file, still real, still inside the project.
                        input.takeIf { isUnchanged(project, file, checked) }?.readNBytes(MAX_FILE_BYTES + 1)
                    }
                } catch (_: IOException) {
                    null
                }
            }
        return when (read) {
            BoundedReader.Outcome.Busy -> {
                throw SessionException.Conflict(FileErrorCodes.READ_TIMED_OUT, "The file could not be read in time.")
            }

            is BoundedReader.Outcome.Done -> {
                read.value ?: throw notFound()
            }
        }
    }

    private fun isUnchanged(
        project: ProjectFolder,
        file: Path,
        checked: BasicFileAttributes,
    ): Boolean {
        val now = attributesOrNull(file, LinkOption.NOFOLLOW_LINKS)
        return now != null &&
            now.isRegularFile &&
            now.fileKey() == checked.fileKey() &&
            realPathOrNull(file) == file &&
            project.isServable(file)
    }

    private fun withheld() =
        SessionException.Forbidden(
            FileErrorCodes.WITHHELD,
            "Rafiq does not show files that usually hold secrets, such as .env and private keys.",
        )

    private fun notFound() = SessionException.NotFound(FileErrorCodes.FILE_NOT_FOUND, "Nothing is at that path.")

    private companion object {
        /** How many entries of one folder are read before the listing is cut short, as the project picker does. */
        const val MAX_SCANNED_ENTRIES = 20_000
    }
}

private fun attributesOrNull(
    path: Path,
    vararg options: LinkOption,
): BasicFileAttributes? =
    try {
        Files.readAttributes(path, BasicFileAttributes::class.java, *options)
    } catch (_: IOException) {
        null
    }

/** How far into a file git looks for a zero byte to call it binary. The file routes use the same rule. */
private const val BINARY_SNIFF_BYTES = 8000

/** git's rule: a zero byte near the start means binary. */
internal fun looksBinary(bytes: ByteArray): Boolean {
    val end = minOf(bytes.size, BINARY_SNIFF_BYTES)
    for (index in 0 until end) if (bytes[index] == 0.toByte()) return true
    return false
}

/**
 * Where to cut [bytes] to keep at most [limit] of them: after the last line break before [limit], or failing that
 * at the start of a UTF-8 character, so the text never ends in half a character.
 */
internal fun cutPoint(
    bytes: ByteArray,
    limit: Int,
): Int {
    if (bytes.size <= limit) return bytes.size
    val lastBreak = (limit - 1 downTo 0).firstOrNull { bytes[it] == NEWLINE }
    var end = limit
    while (end > 0 && (bytes[end].toInt() and UTF8_CONTINUATION_MASK) == UTF8_CONTINUATION) end--
    return lastBreak?.plus(1) ?: end
}

private const val NEWLINE = '\n'.code.toByte()
private const val UTF8_CONTINUATION_MASK = 0xC0
private const val UTF8_CONTINUATION = 0x80
