@file:Suppress("TooManyFunctions") // One preview per state that lays out differently.

package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.ui.fold.previewHalfFoldHinge
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

private const val PREVIEW_IMAGE_BYTES = 48_200L
private const val PREVIEW_WAIT_MS = 30_000L

private val previewChanges =
    GitDiff(
        scope = DiffScope.HEAD,
        files =
            listOf(
                DiffFile("src/forecast/Units.kt", change = FileChangeKind.MODIFIED, additions = 12, deletions = 4),
                DiffFile("src/forecast/Wind.kt", "src/forecast/Breeze.kt", FileChangeKind.RENAMED, 2, 2),
                DiffFile(
                    "docs/forecast-api-and-every-unit-it-reports-in-detail.md",
                    change = FileChangeKind.ADDED,
                    additions = 80,
                    deletions = 0,
                ),
                DiffFile("assets/logo.png", change = FileChangeKind.MODIFIED, binary = true),
                DiffFile(".env", change = FileChangeKind.MODIFIED, withheld = true),
                DiffFile("src/legacy/Parser.kt", change = FileChangeKind.DELETED, additions = 0, deletions = 140),
            ),
        filesTruncated = true,
        untracked = listOf("src/forecast/UnitsTest.kt"),
    )

private val previewPatch =
    """
    diff --git a/src/forecast/Units.kt b/src/forecast/Units.kt
    --- a/src/forecast/Units.kt
    +++ b/src/forecast/Units.kt
    @@ -10,6 +10,7 @@ object Units {
         fun parse(raw: String): Unit =
             when (raw) {
    -            "C" -> Unit.CELSIUS
    +            "C", "celsius" -> Unit.CELSIUS
    +            "K" -> Unit.KELVIN
                 "F" -> Unit.FAHRENHEIT
                 else -> error("Unknown unit ${'$'}raw, expected one of the units the forecast API documents")
             }
    """.trimIndent()

private val previewFolder =
    FolderState(
        path = "src/forecast",
        listing =
            Loadable.Ready(
                FolderPage(
                    entries =
                        listOf(
                            FileEntry("api", FileKind.FOLDER),
                            FileEntry("Units.kt", FileKind.FILE, 2_140),
                            FileEntry("Wind.kt", FileKind.FILE, 980, link = true),
                            FileEntry(".env", FileKind.FILE, 120, withheld = true),
                            FileEntry("cache.sock", FileKind.OTHER),
                        ),
                    nextCursor = "next",
                    truncated = false,
                ),
            ),
    )

private fun changesState(viewer: Viewer? = null) =
    ProjectState(changes = ChangesState(diff = Loadable.Ready(previewChanges)), folder = previewFolder, viewer = viewer)

private val patchViewer =
    Viewer.Change(
        "src/forecast/Units.kt",
        previewChanges.files.first(),
        Loadable.Ready(ChangeBody.Patch(CodeText.ofPatch(parsePatch(previewPatch)), truncated = false)),
    )

private val fileViewer =
    Viewer.File(
        "src/forecast/Units.kt",
        Loadable.Ready(
            FileBody.Text(
                CodeText.ofFile(fileLines(previewPatch.lines().drop(4).joinToString("\n") { it.drop(1) })),
                sizeBytes = 3_400_000,
                truncated = true,
            ),
        ),
    )

@Composable
private fun PreviewSurface(content: @Composable () -> Unit) {
    RafiqTheme { Surface(color = MaterialTheme.colorScheme.background) { content() } }
}

@Preview(name = "Changes", widthDp = 412, heightDp = 920)
@Composable
private fun ChangesPreview() {
    PreviewSurface { ProjectScreen(changesState(), ProjectActions(), wrap = true) }
}

@Preview(name = "Changes, loading", widthDp = 412, heightDp = 500)
@Composable
private fun ChangesLoadingPreview() {
    PreviewSurface { ProjectScreen(ProjectState(), ProjectActions(), wrap = true) }
}

@Preview(name = "Changes, nothing staged", widthDp = 412, heightDp = 500)
@Composable
private fun ChangesEmptyPreview() {
    val state = ProjectState(changes = ChangesState(DiffScope.STAGED, Loadable.Ready(GitDiff(DiffScope.STAGED))))
    PreviewSurface { ProjectScreen(state, ProjectActions(), wrap = true) }
}

@Preview(name = "Changes, git failed", widthDp = 412, heightDp = 500)
@Composable
private fun ChangesFailedPreview() {
    val state = ProjectState(changes = ChangesState(diff = Loadable.Failed(FileProblem.GIT_FAILED)))
    PreviewSurface { ProjectScreen(state, ProjectActions(), wrap = true) }
}

@Preview(name = "Changes, rate limited", widthDp = 412, heightDp = 500)
@Composable
private fun ChangesRateLimitedPreview() {
    val failure = Loadable.Failed(FileProblem.RATE_LIMITED, retryAfterMs = PREVIEW_WAIT_MS)
    PreviewSurface {
        ProjectScreen(
            ProjectState(changes = ChangesState(diff = failure)),
            ProjectActions(),
            wrap = true,
        )
    }
}

@Preview(name = "Changes, not accepted", widthDp = 412, heightDp = 500)
@Composable
private fun ChangesUnauthorizedPreview() {
    val failure = Loadable.Failed(FileProblem.UNAUTHORIZED)
    PreviewSurface {
        ProjectScreen(
            ProjectState(changes = ChangesState(diff = failure)),
            ProjectActions(),
            wrap = true,
        )
    }
}

@Preview(name = "Patch, wrapped", widthDp = 412, heightDp = 920)
@Composable
private fun PatchWrappedPreview() {
    PreviewSurface { ProjectScreen(changesState(patchViewer), ProjectActions(), wrap = true) }
}

@Preview(name = "Patch, sideways", widthDp = 412, heightDp = 920)
@Composable
private fun PatchSidewaysPreview() {
    PreviewSurface { ProjectScreen(changesState(patchViewer), ProjectActions(), wrap = false) }
}

@Preview(name = "Change, withheld", widthDp = 412, heightDp = 500)
@Composable
private fun ChangeWithheldPreview() {
    val viewer = Viewer.Change(".env", previewChanges.files.first { it.withheld }, Loadable.Ready(ChangeBody.Withheld))
    PreviewSurface { ProjectScreen(changesState(viewer), ProjectActions(), wrap = true) }
}

@Preview(name = "Change, not in this list", widthDp = 412, heightDp = 500)
@Composable
private fun ChangeUnchangedPreview() {
    val viewer = Viewer.Change("src/forecast/Api.kt", null, Loadable.Ready(ChangeBody.Unchanged(canOpen = true)))
    PreviewSurface { ProjectScreen(changesState(viewer), ProjectActions(), wrap = true) }
}

@Preview(name = "Files", widthDp = 412, heightDp = 920)
@Composable
private fun FilesPreview() {
    PreviewSurface { ProjectScreen(changesState().copy(tab = ProjectTab.FILES), ProjectActions(), wrap = true) }
}

@Preview(name = "Files, not in git", widthDp = 412, heightDp = 700)
@Composable
private fun FilesNotGitPreview() {
    val state =
        ProjectState(
            tab = ProjectTab.FILES,
            changes = ChangesState(diff = Loadable.Failed(FileProblem.NOT_A_REPO)),
            folder = previewFolder,
        )
    PreviewSurface { ProjectScreen(state, ProjectActions(), wrap = true) }
}

@Preview(name = "File, cut at 1 MiB", widthDp = 412, heightDp = 920)
@Composable
private fun FilePreview() {
    PreviewSurface { ProjectScreen(changesState(fileViewer), ProjectActions(), wrap = true) }
}

@Preview(name = "File, binary", widthDp = 412, heightDp = 500)
@Composable
private fun FileBinaryPreview() {
    val viewer = Viewer.File("assets/logo.png", Loadable.Ready(FileBody.Binary(PREVIEW_IMAGE_BYTES)))
    PreviewSurface { ProjectScreen(changesState(viewer), ProjectActions(), wrap = true) }
}

@Preview(name = "No project folder", widthDp = 412, heightDp = 600)
@Composable
private fun NoProjectFolderPreview() {
    val state = ProjectState(changes = ChangesState(diff = Loadable.Failed(FileProblem.NO_PROJECT_FOLDER)))
    PreviewSurface { ProjectScreen(state, ProjectActions(), wrap = true) }
}

@Preview(name = "Cover screen", widthDp = 399, heightDp = 353)
@Composable
private fun CoverPreview() {
    PreviewSurface { ProjectScreen(changesState(), ProjectActions(), wrap = true) }
}

@Preview(name = "Half folded, patch open", widthDp = 360, heightDp = 840)
@Composable
private fun HalfFoldedPreview() {
    PreviewSurface {
        ProjectScreen(changesState(patchViewer), ProjectActions(), wrap = true, hinge = previewHalfFoldHinge)
    }
}

@Preview(name = "Half folded, nothing open", widthDp = 360, heightDp = 840)
@Composable
private fun HalfFoldedEmptyPreview() {
    PreviewSurface {
        ProjectScreen(changesState(), ProjectActions(), wrap = true, hinge = previewHalfFoldHinge)
    }
}

@Preview(name = "Files button")
@Composable
private fun FilesButtonPreview() {
    PreviewSurface { ProjectFilesButton(onClick = {}) }
}
