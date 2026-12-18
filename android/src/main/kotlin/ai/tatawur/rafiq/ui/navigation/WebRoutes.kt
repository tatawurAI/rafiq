package ai.tatawur.rafiq.ui.navigation

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.client.web.WebOrigin
import ai.tatawur.rafiq.web.Outcome
import ai.tatawur.rafiq.web.PreviewBrowserRoute
import ai.tatawur.rafiq.web.PreviewBrowserViewModel
import ai.tatawur.rafiq.web.SignInBrowserRoute
import ai.tatawur.rafiq.web.SignInBrowserViewModel
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument

/** The in-app browsers' destinations (ADR 0015). Each is a screen of its own, above the session it belongs to. */
internal object WebRoutes {
    const val AUTH_ID = "authId"
    const val PREVIEW_ID = "previewId"
    const val PREVIEW_PATH = "path"
    const val SIGN_IN = "session/{${Routes.SESSION_ID}}/sign-in/{$AUTH_ID}"
    const val PREVIEW = "session/{${Routes.SESSION_ID}}/preview/{$PREVIEW_ID}?$PREVIEW_PATH={$PREVIEW_PATH}"

    // Ids are opaque and may hold any character, so they are encoded into the route.
    fun signIn(
        sessionId: String,
        authId: String,
    ) = "session/${Uri.encode(sessionId)}/sign-in/${Uri.encode(authId)}"

    // The path is left out at the root, so the route for a plain Open stays as it was.
    fun preview(
        sessionId: String,
        previewId: String,
        path: String = ROOT_PATH,
    ): String {
        val route = "session/${routeEncode(sessionId)}/preview/${routeEncode(previewId)}"
        return if (path == ROOT_PATH) route else "$route?$PREVIEW_PATH=${routeEncode(path)}"
    }

    /**
     * [text] encoded as `Uri.encode` does: everything but letters, digits and `-_.!~*'()` as UTF-8 `%XX`.
     * Navigation decodes an argument exactly once, so a path that already holds `%20` arrives as written.
     * Plain Kotlin, so a JVM test can check the round trip.
     */
    fun routeEncode(text: String): String =
        buildString {
            text.toByteArray(Charsets.UTF_8).forEach { byte ->
                val char = (byte.toInt() and BYTE_MASK).toChar()
                if ((char.isLetterOrDigit() && char.code < ASCII_END) || char in UNRESERVED) {
                    append(char)
                } else {
                    append('%').append("%02X".format(char.code))
                }
            }
        }

    private const val UNRESERVED = "-_.!~*'()"
    private const val ASCII_END = 0x80
    private const val BYTE_MASK = 0xff
}

/**
 * Adds the sign-in and preview browsers to the graph.
 *
 * @param bridgeUrl the paired server's URL, whose origin both browsers block. Without one they open nothing.
 */
internal fun NavGraphBuilder.webBrowsers(
    sessions: SessionRepository,
    navController: NavHostController,
    bridgeUrl: () -> String?,
) {
    composable(
        route = WebRoutes.SIGN_IN,
        arguments =
            listOf(
                navArgument(Routes.SESSION_ID) { type = NavType.StringType },
                navArgument(WebRoutes.AUTH_ID) { type = NavType.StringType },
            ),
    ) { entry ->
        val sessionId = entry.arguments?.getString(Routes.SESSION_ID) ?: return@composable
        val authId = entry.arguments?.getString(WebRoutes.AUTH_ID) ?: return@composable
        val close: () -> Unit = { navController.popIfCurrent(entry) }
        val origin = bridgeUrl()?.let(WebOrigin::of)
        if (origin == null) {
            NotPaired(close)
            return@composable
        }
        val viewModel =
            viewModel(key = "sign-in:$authId") { SignInBrowserViewModel(sessions, sessionId, authId, origin) }
        SignInBrowserRoute(viewModel, onClose = close)
    }
    composable(
        route = WebRoutes.PREVIEW,
        arguments =
            listOf(
                navArgument(Routes.SESSION_ID) { type = NavType.StringType },
                navArgument(WebRoutes.PREVIEW_ID) { type = NavType.StringType },
                navArgument(WebRoutes.PREVIEW_PATH) {
                    type = NavType.StringType
                    defaultValue = ROOT_PATH
                },
            ),
    ) { entry ->
        val sessionId = entry.arguments?.getString(Routes.SESSION_ID) ?: return@composable
        val previewId = entry.arguments?.getString(WebRoutes.PREVIEW_ID) ?: return@composable
        val path = entry.arguments?.getString(WebRoutes.PREVIEW_PATH) ?: ROOT_PATH
        val close: () -> Unit = { navController.popIfCurrent(entry) }
        val origin = bridgeUrl()?.let(WebOrigin::of)
        if (origin == null) {
            NotPaired(close)
            return@composable
        }
        // Keyed by the path too: the same preview opened at another page is a new browser, with a ticket of its own.
        val viewModel =
            viewModel(key = "preview:$previewId:$path") {
                PreviewBrowserViewModel(sessions, sessionId, previewId, origin, path)
            }
        PreviewBrowserRoute(viewModel, onClose = close)
    }
}

/**
 * Pops [entry] only while it is the screen on top. A browser closes itself late, as the sign-in browser does
 * after showing "Delivered", and by then you may have left it already. A plain pop would take the session too.
 */
internal fun NavHostController.popIfCurrent(entry: NavBackStackEntry) {
    if (isOwnEntryOnTop(currentBackStackEntry?.id, entry.id)) popBackStack()
}

/** True when the entry on top, [currentEntryId], is [ownEntryId]. Null means the back stack is empty. */
internal fun isOwnEntryOnTop(
    currentEntryId: String?,
    ownEntryId: String,
): Boolean = currentEntryId == ownEntryId

/** Opens the sign-in browser for sign-in [authId] of session [sessionId], once however often it is tapped. */
internal fun NavHostController.openSignIn(
    sessionId: String,
    authId: String,
) = navigate(WebRoutes.signIn(sessionId, authId)) { launchSingleTop = true }

/** Opens the preview browser for preview [previewId] of session [sessionId], landing at [path]. */
internal fun NavHostController.openPreview(
    sessionId: String,
    previewId: String,
    path: String = ROOT_PATH,
) = navigate(WebRoutes.preview(sessionId, previewId, path)) { launchSingleTop = true }

@Composable
private fun NotPaired(onClose: () -> Unit) {
    Box(Modifier.safeDrawingPadding()) { Outcome(R.string.web_not_paired, onClose) }
}
