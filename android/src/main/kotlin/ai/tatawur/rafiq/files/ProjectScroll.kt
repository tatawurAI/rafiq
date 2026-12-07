package ai.tatawur.rafiq.files

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable

/**
 * Where the viewer, the Changes list and the Files list are scrolled to. The project screen holds it above the
 * fold split, so folding, unfolding or turning wrapping on and off moves the lists between panes and they keep
 * their place, as the session timeline does.
 */
@Stable
internal class ProjectScroll(
    val viewer: LazyListState,
    val changes: LazyListState,
    val folder: LazyListState,
)

/**
 * A [ProjectScroll] that survives recreation. The viewer's place belongs to the change or file it shows, and the
 * Files list's place to the folder it lists, so opening another one starts at its top.
 */
@Composable
internal fun rememberProjectScroll(
    viewer: Viewer?,
    folderPath: String,
): ProjectScroll {
    val viewerList = rememberSaveable(viewerScrollKey(viewer), saver = LazyListState.Saver) { LazyListState() }
    val changesList = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val folderList = rememberSaveable(folderPath, saver = LazyListState.Saver) { LazyListState() }
    return remember(viewerList, changesList, folderList) { ProjectScroll(viewerList, changesList, folderList) }
}

/** What the viewer's scroll position belongs to: a change and a file at one path are read apart. */
internal fun viewerScrollKey(viewer: Viewer?): String? =
    when (viewer) {
        null -> null
        is Viewer.Change -> "change:${viewer.path}"
        is Viewer.File -> "file:${viewer.path}"
    }
