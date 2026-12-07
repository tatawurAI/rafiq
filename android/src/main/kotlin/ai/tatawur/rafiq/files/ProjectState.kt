package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.GitDiff

/** Something the screen asked your server for: on its way, here, or refused. */
sealed interface Loadable<out T> {
    data object Loading : Loadable<Nothing>

    data class Ready<T>(
        val value: T,
    ) : Loadable<T>

    /**
     * @property retryAfterMs how long your server asked the app to wait before trying again, or null when it
     *   did not say.
     */
    data class Failed(
        val problem: FileProblem,
        val retryAfterMs: Long? = null,
    ) : Loadable<Nothing>
}

/** The two lists the project screen offers. */
enum class ProjectTab { CHANGES, FILES }

/**
 * Everything the project screen shows: the Changes list, the Files list, and the change or file open in the
 * viewer.
 *
 * @property viewer the patch or file being read, or null when only the lists show.
 */
data class ProjectState(
    val tab: ProjectTab = ProjectTab.CHANGES,
    val changes: ChangesState = ChangesState(),
    val folder: FolderState = FolderState(),
    val viewer: Viewer? = null,
) {
    /** False once your server says the project folder is not in git, so the screen offers Files only. */
    val hasGit: Boolean
        get() = (changes.diff as? Loadable.Failed)?.problem != FileProblem.NOT_A_REPO

    /** The project folder itself is off limits, so neither list can show anything. */
    val noProjectFolder: Boolean
        get() =
            (changes.diff as? Loadable.Failed)?.problem == FileProblem.NO_PROJECT_FOLDER ||
                (folder.listing as? Loadable.Failed)?.problem == FileProblem.NO_PROJECT_FOLDER
}

/** The Changes list: what git sees in one [scope]. */
data class ChangesState(
    val scope: DiffScope = DiffScope.HEAD,
    val diff: Loadable<GitDiff> = Loadable.Loading,
)

/** The Files list: one folder and the pages of it read so far. */
data class FolderState(
    val path: String = "",
    val listing: Loadable<FolderPage> = Loadable.Loading,
)

/**
 * The entries of a folder read so far.
 *
 * @property nextCursor where the next page starts, or null once every page is here.
 * @property truncated your server reads only part of a very large folder, so some entries never show.
 * @property more the state of the next page while it loads or after it failed.
 */
data class FolderPage(
    val entries: List<FileEntry>,
    val nextCursor: String?,
    val truncated: Boolean,
    val more: MorePage = MorePage.Idle,
)

/** The next page of a folder. */
sealed interface MorePage {
    data object Idle : MorePage

    data object Loading : MorePage

    data class Failed(
        val failure: Loadable.Failed,
    ) : MorePage
}

/** What the viewer shows: one file's patch, or one file's text. */
sealed interface Viewer {
    /** The file, relative to the project folder, or the path a tool card gave. */
    val path: String

    /**
     * One file's changes.
     *
     * @property file the changed file, or null when the path matched none in this scope.
     */
    data class Change(
        override val path: String,
        val file: DiffFile?,
        val body: Loadable<ChangeBody>,
    ) : Viewer

    /** One file's text. */
    data class File(
        override val path: String,
        val body: Loadable<FileBody>,
    ) : Viewer
}

/** What a [Viewer.Change] can show. */
sealed interface ChangeBody {
    /**
     * The patch, as rows to draw.
     *
     * @property truncated your server cut the patch at 1 MiB.
     */
    data class Patch(
        val code: CodeText,
        val truncated: Boolean,
    ) : ChangeBody

    /** git sees the file as binary, so there are no lines to show. */
    data object Binary : ChangeBody

    /** The file's name marks it as holding secrets, so your server leaves it out of the patch. */
    data object Withheld : ChangeBody

    /**
     * The file has no changes in this scope.
     *
     * @property canOpen the path is relative to the project folder, so the whole file can be opened.
     */
    data class Unchanged(
        val canOpen: Boolean,
    ) : ChangeBody
}

/** What a [Viewer.File] can show. */
sealed interface FileBody {
    /**
     * The file's lines, as rows to draw.
     *
     * @property sizeBytes the whole file's size, also when only its start came.
     * @property truncated only the first 1 MiB came.
     */
    data class Text(
        val code: CodeText,
        val sizeBytes: Long,
        val truncated: Boolean,
    ) : FileBody

    /** The file looks binary, so your server sends no text. */
    data class Binary(
        val sizeBytes: Long,
    ) : FileBody

    /** The file's name marks it as holding secrets, so your server does not send it. */
    data object Withheld : FileBody
}
