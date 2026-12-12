package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import androidx.compose.material3.Icon
import androidx.navigation.NavHostController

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
