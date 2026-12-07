package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavHostController

/** The session header's button to the Files and changes screen. */
@Composable
fun ProjectFilesButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(
            painter = painterResource(R.drawable.ic_folder),
            contentDescription = stringResource(R.string.files_open),
            modifier = Modifier.size(RafiqTheme.spacing.icon),
            tint = RafiqTheme.colors.text,
        )
    }
}

/**
 * Opens the Files and changes screen of session [sessionId], on the change to [changed] when it is given.
 * A second tap while the screen is on top does not stack another copy.
 */
fun NavHostController.openProject(
    sessionId: String,
    changed: String? = null,
) = navigate(FilesRoutes.project(sessionId, changed)) { launchSingleTop = true }

/** The session header's way to the Files and changes screen, or null when the app offers none. */
fun NavHostController.filesAction(
    files: ProjectFiles?,
    sessionId: String,
): (() -> Unit)? = files?.let { { openProject(sessionId) } }

/** An edit card's way to the change it made, or null when the app offers none. */
fun NavHostController.showChangeAction(
    files: ProjectFiles?,
    sessionId: String,
): ((path: String) -> Unit)? = files?.let { { path -> openProject(sessionId, path) } }
