package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileEntry
import androidx.compose.runtime.Immutable

/**
 * What the project screen can ask its state holder or the navigation to do. Previews pass the no-op defaults.
 *
 * @property onBack leaves the screen.
 * @property onWrap wraps long lines in the viewer, or lets them scroll sideways.
 * @property onPairAgain forgets the refused pairing, for when your server no longer accepts this phone.
 */
@Immutable
data class ProjectActions(
    val onBack: () -> Unit = {},
    val onTab: (ProjectTab) -> Unit = {},
    val onScope: (DiffScope) -> Unit = {},
    val onRetryChanges: () -> Unit = {},
    val onOpenChange: (DiffFile) -> Unit = {},
    val onOpenFile: (path: String) -> Unit = {},
    val onOpenFolder: (path: String) -> Unit = {},
    val onOpenEntry: (FileEntry) -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onRetryFolder: () -> Unit = {},
    val onRetryViewer: () -> Unit = {},
    val onCloseViewer: () -> Unit = {},
    val onWrap: (Boolean) -> Unit = {},
    val onPairAgain: () -> Unit = {},
)
