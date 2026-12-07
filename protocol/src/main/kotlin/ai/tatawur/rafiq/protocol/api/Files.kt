package ai.tatawur.rafiq.protocol.api

import ai.tatawur.rafiq.protocol.FileChangeKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Body of `GET /files?session=<id>&path=<relative path>&after=<cursor>`: one page of the entries directly inside a
 * folder of the session's project. Names and sizes only. The app shows it as a file browser and opens a file
 * with `GET /files/content`.
 *
 * Every path on these routes is relative to the session's project folder and uses `/`. A path that leaves the
 * folder, by `..`, an absolute path or a symlink, gets 403 with [FileErrorCodes.OUTSIDE_PROJECT].
 *
 * @property path the folder that was listed, relative to the project folder. Empty for the project folder itself.
 * @property entries the entries, sorted by name, at most [MAX_FILE_ENTRIES]. `.git` is never listed.
 * @property nextCursor pass it back as `after` to get the next page. Null on the last page. It is opaque.
 * @property truncated true when the folder holds more entries than the bridge reads, so some are never listed.
 */
@Serializable
data class FileListing(
    @SerialName("path") val path: String,
    @SerialName("entries") val entries: List<FileEntry> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
    @SerialName("truncated") val truncated: Boolean = false,
)

/**
 * One entry of a [FileListing].
 *
 * @property name the entry's name in its folder.
 * @property kind what it is. For a symlink, what it points at, when that is inside the project folder.
 * @property sizeBytes the size of a file in bytes. Null for anything that is not a file.
 * @property link true when the entry is a symlink. A link that points out of the project folder, or at nothing,
 *   has the kind [FileKind.OTHER] and cannot be opened.
 * @property withheld true when the bridge does not serve this file's contents because its name marks it as
 *   holding secrets, such as `.env`. The app shows the name without offering to open it.
 */
@Serializable
data class FileEntry(
    @SerialName("name") val name: String,
    @SerialName("kind") val kind: FileKind = FileKind.UNKNOWN,
    @SerialName("size_bytes") val sizeBytes: Long? = null,
    @SerialName("link") val link: Boolean = false,
    @SerialName("withheld") val withheld: Boolean = false,
)

/** What a [FileEntry] is. */
@Serializable
enum class FileKind {
    @SerialName("file")
    FILE,

    @SerialName("folder")
    FOLDER,

    /** A device, socket, pipe, or a link that leads out of the project folder. It cannot be opened. */
    @SerialName("other")
    OTHER,

    @SerialName("unknown")
    UNKNOWN,
}

/**
 * Body of `GET /files/content?session=<id>&path=<relative path>`: a file of the session's project as text, for the
 * whole-file view.
 *
 * At most [MAX_FILE_BYTES] are read. The text is decoded as UTF-8, with bytes that are not valid UTF-8 shown as
 * the replacement character.
 *
 * @property path the file, relative to the project folder.
 * @property sizeBytes the file's whole size in bytes, also when only part of it is sent.
 * @property text the contents. Null when [binary] is true.
 * @property binary true when the file looks binary, because its first bytes hold a zero byte. No text is sent.
 * @property truncated true when the file is larger than [MAX_FILE_BYTES] and [text] holds only its start, cut at
 *   the end of a line.
 */
@Serializable
data class FileContent(
    @SerialName("path") val path: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("text") val text: String? = null,
    @SerialName("binary") val binary: Boolean = false,
    @SerialName("truncated") val truncated: Boolean = false,
)

/** What `GET /git/diff` compares. Sent as the `scope` query parameter, by its wire name. */
@Serializable
enum class DiffScope(
    /** The value of the `scope` query parameter. */
    val wireName: String,
) {
    /** The working tree, staged or not, against the last commit: everything since `HEAD`. The default. */
    @SerialName("head")
    HEAD("head"),

    /** What is staged against the last commit, as `git diff --cached`. */
    @SerialName("staged")
    STAGED("staged"),

    /** The working tree against what is staged, as plain `git diff`. */
    @SerialName("unstaged")
    UNSTAGED("unstaged"),

    @SerialName("unknown")
    UNKNOWN("unknown"),
}

/**
 * Body of `GET /git/diff?session=<id>&scope=<scope>&path=<relative path>`: what changed in the session's project
 * folder, for the diff view. Only changes inside the project folder are shown, also when the folder is part of a
 * larger repository, and every path is relative to the project folder.
 *
 * A folder that is not in a git repository gets 409 with [FileErrorCodes.NOT_A_REPO].
 *
 * @property scope what was compared.
 * @property files every changed file in the scope, also when `path` asked for one file's patch, at most
 *   [MAX_DIFF_FILES].
 * @property filesTruncated true when more files changed than [files] holds.
 * @property patch the unified diff, for the one file named by `path` or else for all of [files]. Files that are
 *   [DiffFile.withheld] are left out of it. Empty when nothing changed.
 * @property truncated true when the patch was longer than [MAX_DIFF_BYTES] and was cut at the end of a line. Ask
 *   for one file with `path` to see more.
 * @property untracked new files git does not track yet and does not ignore, relative to the project folder, at most
 *   [MAX_DIFF_FILES]. They are not in [patch]. Open them with `GET /files/content`.
 * @property untrackedTruncated true when there are more untracked files than [untracked] holds.
 */
@Serializable
data class GitDiff(
    @SerialName("scope") val scope: DiffScope = DiffScope.UNKNOWN,
    @SerialName("files") val files: List<DiffFile> = emptyList(),
    @SerialName("files_truncated") val filesTruncated: Boolean = false,
    @SerialName("patch") val patch: String = "",
    @SerialName("truncated") val truncated: Boolean = false,
    @SerialName("untracked") val untracked: List<String> = emptyList(),
    @SerialName("untracked_truncated") val untrackedTruncated: Boolean = false,
)

/**
 * One changed file of a [GitDiff].
 *
 * @property path where the file is now, relative to the project folder. For a deleted file, where it was.
 * @property oldPath where a renamed file was. Null when it was not renamed.
 * @property change how it changed.
 * @property additions lines added. Null for a binary file.
 * @property deletions lines removed. Null for a binary file.
 * @property binary true when git sees the file as binary, so the patch holds no lines for it.
 * @property withheld true when its name marks it as holding secrets, such as `.env`, so it is not in the patch.
 */
@Serializable
data class DiffFile(
    @SerialName("path") val path: String,
    @SerialName("old_path") val oldPath: String? = null,
    @SerialName("change") val change: FileChangeKind = FileChangeKind.UNKNOWN,
    @SerialName("additions") val additions: Int? = null,
    @SerialName("deletions") val deletions: Int? = null,
    @SerialName("binary") val binary: Boolean = false,
    @SerialName("withheld") val withheld: Boolean = false,
)

/** Error codes of `GET /files`, `GET /files/content` and `GET /git/diff`, as [ApiErrorDetail.code]. */
object FileErrorCodes {
    /** 400. The `session` query parameter is missing. */
    const val MISSING_SESSION = "missing_session"

    /** 404. No session with that id is visible to you. */
    const val SESSION_NOT_FOUND = "session_not_found"

    /**
     * 409. The session's project folder is gone, or is the file system root or your home folder, which the bridge
     * never serves files from.
     */
    const val NO_PROJECT = "no_project_folder"

    /** 400. The path is absolute, or is not a valid path. */
    const val INVALID_PATH = "invalid_path"

    /** 403. The path leaves the project folder, by `..` or a symlink. */
    const val OUTSIDE_PROJECT = "outside_project"

    /** 403. The path is inside `.git`, which the bridge never serves. */
    const val GIT_INTERNALS = "git_internals"

    /** 403. The file's name marks it as holding secrets, such as `.env`. See [FileEntry.withheld]. */
    const val WITHHELD = "file_withheld"

    /** 404. Nothing is at that path. */
    const val FILE_NOT_FOUND = "file_not_found"

    /** 400. `GET /files` was asked for something that is not a folder. */
    const val NOT_A_FOLDER = "not_a_folder"

    /** 400. `GET /files/content` was asked for something that is not a regular file. */
    const val NOT_A_FILE = "not_a_file"

    /** 400. The `scope` query parameter is not one of the [DiffScope] wire names. */
    const val INVALID_SCOPE = "invalid_scope"

    /** 409. The project folder is not in a git repository, or git is not installed. */
    const val NOT_A_REPO = "not_a_git_repo"

    /** 409. git failed or took too long, or the repository is set up so git would read or run something outside it. */
    const val GIT_FAILED = "git_failed"

    /** 409. The file could not be read in time. Try again. */
    const val READ_TIMED_OUT = "read_timed_out"
}

/** The most entries one page of `GET /files` holds. */
const val MAX_FILE_ENTRIES = 500

/** The most bytes of a file `GET /files/content` sends: 1 MiB. */
const val MAX_FILE_BYTES = 1024 * 1024

/** The most bytes of patch text `GET /git/diff` sends: 1 MiB. */
const val MAX_DIFF_BYTES = 1024 * 1024

/** The most changed files, and the most untracked files, `GET /git/diff` lists. */
const val MAX_DIFF_FILES = 1000
