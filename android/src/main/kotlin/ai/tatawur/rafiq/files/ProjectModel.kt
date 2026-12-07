package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.GitDiff
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The project screen's state: a session's changes by git, its folders, and the one change or file being read.
 * Read only: nothing here writes to your server.
 *
 * Each list and the viewer keep one request in flight. A newer request cancels the older one, so an answer
 * that comes late never replaces what you asked for since.
 *
 * @param changedPath a file a tool card named, to open once the changes arrive. Relative to the project
 *   folder, or absolute as the agent reported it.
 * @param background where patches and files are split into lines, off the main thread.
 */
@Suppress("TooManyFunctions") // One function per thing you can do on the screen.
class ProjectModel(
    private val files: ProjectFiles,
    private val sessionId: String,
    private val scope: CoroutineScope,
    private val background: CoroutineDispatcher,
    changedPath: String? = null,
) {
    private val mutableState =
        MutableStateFlow(ProjectState(viewer = changedPath?.let { Viewer.Change(it, null, Loadable.Loading) }))
    val state: StateFlow<ProjectState> = mutableState.asStateFlow()

    // A path to open in the viewer once the changes it belongs to have loaded.
    private var pending: String? = changedPath
    private var diffJob: Job? = null
    private var folderJob: Job? = null
    private var viewerJob: Job? = null

    /** Loads the changes and the project folder. */
    fun start() {
        reloadChanges()
        openFolder("")
    }

    fun selectTab(tab: ProjectTab) = mutableState.update { it.copy(tab = tab) }

    /**
     * Shows the changes in [scope]. A change open in the viewer is shown again in the new scope, and its patch
     * from the old scope, if still on its way, is dropped. An open file stays as it is.
     */
    fun setScope(scope: DiffScope) {
        if (scope == mutableState.value.changes.scope) return
        val open = mutableState.value.viewer as? Viewer.Change
        if (open != null) {
            viewerJob?.cancel()
            pending = open.path
        }
        mutableState.update {
            it.copy(
                changes = it.changes.copy(scope = scope),
                viewer = open?.copy(body = Loadable.Loading) ?: it.viewer,
            )
        }
        reloadChanges()
    }

    fun reloadChanges() {
        val scopeNow = mutableState.value.changes.scope
        mutableState.update { it.copy(changes = it.changes.copy(diff = Loadable.Loading)) }
        diffJob?.cancel()
        diffJob =
            scope.launch {
                val result = files.diff(sessionId, scopeNow)
                val diff = if (result is CommandResult.Ok) Loadable.Ready(result.value) else failed(result)
                val notARepo = (diff as? Loadable.Failed)?.problem == FileProblem.NOT_A_REPO
                mutableState.update {
                    it.copy(
                        tab = if (notARepo) ProjectTab.FILES else it.tab,
                        changes = it.changes.copy(diff = diff),
                    )
                }
                afterDiff(result)
            }
    }

    /** Opens a changed file's patch in the viewer. */
    fun openChange(file: DiffFile) {
        val body: Loadable<ChangeBody>? =
            when {
                file.withheld -> Loadable.Ready(ChangeBody.Withheld)
                file.binary -> Loadable.Ready(ChangeBody.Binary)
                else -> null
            }
        viewerJob?.cancel()
        pending = null
        mutableState.update { it.copy(viewer = Viewer.Change(file.path, file, body ?: Loadable.Loading)) }
        if (body != null) return
        val scopeNow = mutableState.value.changes.scope
        viewerJob =
            scope.launch {
                val result = files.diff(sessionId, scopeNow, file.path)
                val loaded =
                    if (result is CommandResult.Ok) {
                        val code = withContext(background) { CodeText.ofPatch(parsePatch(result.value.patch)) }
                        Loadable.Ready(ChangeBody.Patch(code, result.value.truncated))
                    } else {
                        failed(result)
                    }
                mutableState.update { it.copy(viewer = Viewer.Change(file.path, file, loaded)) }
            }
    }

    /** Lists the folder at [path]. */
    fun openFolder(path: String) {
        mutableState.update { it.copy(folder = FolderState(path, Loadable.Loading)) }
        folderJob?.cancel()
        folderJob =
            scope.launch {
                val result = files.listing(sessionId, path)
                val listing =
                    if (result is CommandResult.Ok) {
                        Loadable.Ready(
                            FolderPage(result.value.entries, result.value.nextCursor, result.value.truncated),
                        )
                    } else {
                        failed(result)
                    }
                mutableState.update { it.copy(folder = FolderState(path, listing)) }
            }
    }

    fun reloadFolder() = openFolder(mutableState.value.folder.path)

    /** Fetches the folder's next page and adds it to the list. Does nothing while one is on its way. */
    fun loadMore() {
        val folder = mutableState.value.folder
        val page = (folder.listing as? Loadable.Ready)?.value
        val cursor = page?.nextCursor
        if (cursor == null || page.more == MorePage.Loading) return
        setMore(folder.path, MorePage.Loading)
        folderJob =
            scope.launch {
                val result = files.listing(sessionId, folder.path, cursor)
                if (result !is CommandResult.Ok) {
                    setMore(folder.path, MorePage.Failed(failed(result)))
                    return@launch
                }
                mutableState.update { state ->
                    val current = (state.folder.listing as? Loadable.Ready)?.value
                    if (state.folder.path != folder.path || current == null) return@update state
                    val next =
                        current.copy(
                            // The folder can change between pages. An entry seen twice would break the list's keys.
                            entries = (current.entries + result.value.entries).distinctBy { it.name },
                            nextCursor = result.value.nextCursor,
                            truncated = result.value.truncated,
                            more = MorePage.Idle,
                        )
                    state.copy(folder = state.folder.copy(listing = Loadable.Ready(next)))
                }
            }
    }

    /** Opens a folder entry: a folder lists it, a file opens in the viewer. Anything else cannot be opened. */
    fun openEntry(entry: FileEntry) {
        val path = childPath(mutableState.value.folder.path, entry.name)
        when {
            entry.kind == FileKind.FOLDER -> openFolder(path)
            entry.withheld -> showFile(path, Loadable.Ready(FileBody.Withheld))
            entry.kind == FileKind.FILE -> openFile(path)
            else -> Unit
        }
    }

    /**
     * Opens the file at [path], relative to the project folder, in the viewer. A path that is not
     * project-relative is refused here and never sent to your server.
     */
    fun openFile(path: String) {
        if (!isProjectRelative(path)) {
            showFile(path, Loadable.Failed(FileProblem.INVALID_PATH))
            return
        }
        showFile(path, Loadable.Loading)
        viewerJob =
            scope.launch {
                val result = files.content(sessionId, path)
                val body =
                    when {
                        result is CommandResult.Ok && result.value.binary -> {
                            Loadable.Ready(FileBody.Binary(result.value.sizeBytes))
                        }

                        result is CommandResult.Ok -> {
                            val code =
                                withContext(background) { CodeText.ofFile(fileLines(result.value.text.orEmpty())) }
                            Loadable.Ready(FileBody.Text(code, result.value.sizeBytes, result.value.truncated))
                        }

                        result.fileProblem() == FileProblem.WITHHELD -> {
                            Loadable.Ready(FileBody.Withheld)
                        }

                        else -> {
                            failed(result)
                        }
                    }
                mutableState.update { it.copy(viewer = Viewer.File(path, body)) }
            }
    }

    /** Asks again for what the viewer shows. */
    fun retryViewer() {
        when (val viewer = mutableState.value.viewer) {
            is Viewer.Change -> {
                if (viewer.file != null) {
                    openChange(viewer.file)
                } else {
                    pending = viewer.path
                    mutableState.update { it.copy(viewer = viewer.copy(body = Loadable.Loading)) }
                    reloadChanges()
                }
            }

            is Viewer.File -> {
                openFile(viewer.path)
            }

            // Nothing is open, so there is nothing to ask for.
            null -> {}
        }
    }

    fun closeViewer() {
        viewerJob?.cancel()
        pending = null
        mutableState.update { it.copy(viewer = null) }
    }

    /**
     * Steps back within the screen: closes the viewer, or goes up one folder in Files. False when there is
     * nothing to step back from, so the screen itself should close.
     */
    fun back(): Boolean {
        val state = mutableState.value
        val parent = parentOf(state.folder.path)
        return when {
            state.viewer != null -> {
                closeViewer()
                true
            }

            state.tab == ProjectTab.FILES && parent != null -> {
                openFolder(parent)
                true
            }

            else -> {
                false
            }
        }
    }

    private fun showFile(
        path: String,
        body: Loadable<FileBody>,
    ) {
        viewerJob?.cancel()
        pending = null
        mutableState.update { it.copy(viewer = Viewer.File(path, body)) }
    }

    private fun setMore(
        path: String,
        more: MorePage,
    ) = mutableState.update { state ->
        val page = (state.folder.listing as? Loadable.Ready)?.value
        if (state.folder.path != path || page == null) {
            state
        } else {
            state.copy(folder = state.folder.copy(listing = Loadable.Ready(page.copy(more = more))))
        }
    }

    /** Opens the change a tool card or a scope switch asked for, now that the changes are here. */
    private fun afterDiff(result: CommandResult<GitDiff>) {
        val path = pending ?: return
        when {
            result is CommandResult.Ok -> {
                pending = null
                val file = matchChangedFile(path, result.value.files)
                if (file != null) {
                    openChange(file)
                } else {
                    viewerJob?.cancel()
                    val unchanged = ChangeBody.Unchanged(canOpen = isProjectRelative(path))
                    mutableState.update { it.copy(viewer = Viewer.Change(path, null, Loadable.Ready(unchanged))) }
                }
            }

            result.fileProblem() == FileProblem.NOT_A_REPO -> {
                pending = null
                mutableState.update { it.copy(viewer = null) }
                if (isProjectRelative(path)) openFile(path)
            }

            else -> {
                // Shown in the viewer only when it waits for this path. Retrying there asks again.
                mutableState.update { state ->
                    val open = state.viewer as? Viewer.Change
                    if (open?.path == path) state.copy(viewer = open.copy(body = failed(result))) else state
                }
            }
        }
    }

    private fun failed(result: CommandResult<*>): Loadable.Failed =
        Loadable.Failed(result.fileProblem(), (result as? CommandResult.RateLimited)?.retryAfterMs)
}
