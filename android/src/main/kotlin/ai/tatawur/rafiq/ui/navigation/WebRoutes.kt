package ai.tatawur.rafiq.ui.navigation

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.web.WebOrigin
import ai.tatawur.rafiq.web.LocalWebBrowsers
import ai.tatawur.rafiq.web.Outcome
import ai.tatawur.rafiq.web.PreviewBrowserRoute
import ai.tatawur.rafiq.web.PreviewBrowserViewModel
import ai.tatawur.rafiq.web.SignInBrowserRoute
import ai.tatawur.rafiq.web.SignInBrowserViewModel
import ai.tatawur.rafiq.web.WebBrowsers
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument

/** The in-app browsers' destinations (ADR 0015). Each is a screen of its own, above the session it belongs to. */
internal object WebRoutes {
    const val AUTH_ID = "authId"
    const val PREVIEW_ID = "previewId"
    const val SIGN_IN = "session/{${Routes.SESSION_ID}}/sign-in/{$AUTH_ID}"
    const val PREVIEW = "session/{${Routes.SESSION_ID}}/preview/{$PREVIEW_ID}"

    // Ids are opaque and may hold any character, so they are encoded into the route.
    fun signIn(
        sessionId: String,
        authId: String,
    ) = "session/${Uri.encode(sessionId)}/sign-in/${Uri.encode(authId)}"

    fun preview(
        sessionId: String,
        previewId: String,
    ) = "session/${Uri.encode(sessionId)}/preview/${Uri.encode(previewId)}"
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
        val close: () -> Unit = { navController.popBackStack() }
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
            ),
    ) { entry ->
        val sessionId = entry.arguments?.getString(Routes.SESSION_ID) ?: return@composable
        val previewId = entry.arguments?.getString(WebRoutes.PREVIEW_ID) ?: return@composable
        val close: () -> Unit = { navController.popBackStack() }
        val origin = bridgeUrl()?.let(WebOrigin::of)
        if (origin == null) {
            NotPaired(close)
            return@composable
        }
        val viewModel =
            viewModel(key = "preview:$previewId") { PreviewBrowserViewModel(sessions, sessionId, previewId, origin) }
        PreviewBrowserRoute(viewModel, onClose = close)
    }
}

/** Gives the cards of session [sessionId] a way to open its browsers, for [content]. */
@Composable
internal fun WithWebBrowsers(
    navController: NavHostController,
    sessionId: String,
    content: @Composable () -> Unit,
) {
    val browsers =
        remember(navController, sessionId) {
            object : WebBrowsers {
                override fun openSignIn(authId: String) {
                    navController.navigate(WebRoutes.signIn(sessionId, authId)) { launchSingleTop = true }
                }

                override fun openPreview(previewId: String) {
                    navController.navigate(WebRoutes.preview(sessionId, previewId)) { launchSingleTop = true }
                }
            }
        }
    CompositionLocalProvider(LocalWebBrowsers provides browsers, content = content)
}

@Composable
private fun NotPaired(onClose: () -> Unit) {
    Box(Modifier.safeDrawingPadding()) { Outcome(R.string.web_not_paired, onClose) }
}
