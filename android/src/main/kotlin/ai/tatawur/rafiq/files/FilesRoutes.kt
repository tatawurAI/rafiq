package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.ui.fold.LocalHinge
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument

/** The project screen's destination. */
internal object FilesRoutes {
    private const val SESSION_ID = "sessionId"
    private const val CHANGED = "changed"
    const val PROJECT = "session/{$SESSION_ID}/files?$CHANGED={$CHANGED}"

    /**
     * The project screen of session [sessionId], opened on the change to [changed] when it is given. Both are
     * encoded, since ids are opaque and paths may hold any character.
     */
    fun project(
        sessionId: String,
        changed: String? = null,
    ): String {
        val base = "session/${Uri.encode(sessionId)}/files"
        return if (changed == null) base else "$base?$CHANGED=${Uri.encode(changed)}"
    }

    /** Adds the project screen to the graph, reading the session's files through [files]. */
    fun NavGraphBuilder.projectScreen(
        files: ProjectFiles,
        navController: NavHostController,
    ) {
        composable(
            route = PROJECT,
            arguments =
                listOf(
                    navArgument(SESSION_ID) { type = NavType.StringType },
                    navArgument(CHANGED) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
        ) { entry ->
            val sessionId = entry.arguments?.getString(SESSION_ID) ?: return@composable
            val changed = entry.arguments?.getString(CHANGED)
            val viewModel =
                viewModel(key = "files:$sessionId:${changed.orEmpty()}") {
                    ProjectViewModel(files, sessionId, changed)
                }
            ProjectRoute(viewModel, onBack = { navController.popBackStack() }, hinge = LocalHinge.current)
        }
    }
}

/**
 * Offers the project screen of session [sessionId] to [content], the session view, through
 * [LocalProjectLinks]: its header's Files button and its edit cards' file names. With [enabled] false the
 * session view offers neither.
 */
@Composable
fun ProvideProjectLinks(
    sessionId: String,
    navController: NavHostController,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    val links =
        remember(sessionId, navController, enabled) {
            if (!enabled) return@remember null
            ProjectLinks(
                openFiles = { navController.navigate(FilesRoutes.project(sessionId)) },
                openChange = { path -> navController.navigate(FilesRoutes.project(sessionId, path)) },
            )
        }
    CompositionLocalProvider(LocalProjectLinks provides links, content = content)
}

/** Adds the project screen to the app's graph. See [FilesRoutes.projectScreen]. */
fun NavGraphBuilder.filesRoutes(
    files: ProjectFiles,
    navController: NavHostController,
) = with(FilesRoutes) { projectScreen(files, navController) }
