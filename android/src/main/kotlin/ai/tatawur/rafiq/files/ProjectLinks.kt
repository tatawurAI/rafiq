package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

/**
 * Ways into the project screen from the session view: the header's Files button and the file named on an
 * edit tool card.
 *
 * It travels as a composition local because the session view's header and tool cards sit several layers
 * below the navigation that opens the screen, and threading a callback through every layer would touch each
 * of them. Null, as in previews and before a bridge offers files, hides both ways in.
 *
 * @property openFiles opens the project screen on its lists.
 * @property openChange opens the project screen on the change to a file, as a tool card names it.
 */
@Immutable
data class ProjectLinks(
    val openFiles: () -> Unit,
    val openChange: (path: String) -> Unit,
)

/** The [ProjectLinks] of the session on screen, or null when the session view offers none. */
val LocalProjectLinks = staticCompositionLocalOf<ProjectLinks?> { null }

/** The session header's button to the project screen. Shows nothing when [LocalProjectLinks] is null. */
@Composable
fun ProjectFilesButton(modifier: Modifier = Modifier) {
    val links = LocalProjectLinks.current ?: return
    IconButton(onClick = links.openFiles, modifier = modifier) {
        Icon(
            painter = painterResource(R.drawable.ic_folder),
            contentDescription = stringResource(R.string.files_open),
            modifier = Modifier.size(RafiqTheme.spacing.icon),
            tint = RafiqTheme.colors.text,
        )
    }
}
