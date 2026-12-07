package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.web.PreviewBrowserModel
import ai.tatawur.rafiq.client.web.PreviewState
import ai.tatawur.rafiq.client.web.SignInBrowserModel
import ai.tatawur.rafiq.client.web.SignInState
import ai.tatawur.rafiq.client.web.WebOrigin
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Opens the in-app browsers for the session on screen. The session's cards reach it through
 * [LocalWebBrowsers], the way a plain link reaches `LocalUriHandler`, so the timeline does not thread two more
 * callbacks through every layer.
 */
interface WebBrowsers {
    /** Opens the sign-in browser for sign-in [authId] of the session on screen. */
    fun openSignIn(authId: String)

    /** Opens the preview browser for preview [previewId] of the session on screen. */
    fun openPreview(previewId: String)
}

/** The browsers for the session on screen, or null where there are none, such as in a preview. */
val LocalWebBrowsers = staticCompositionLocalOf<WebBrowsers?> { null }

/** The sign-in browser's state holder: [SignInBrowserModel] in the screen's scope. */
class SignInBrowserViewModel(
    repository: SessionRepository,
    sessionId: String,
    authId: String,
    bridgeOrigin: WebOrigin,
) : ViewModel() {
    private val model = SignInBrowserModel(repository, sessionId, authId, bridgeOrigin, viewModelScope)

    val state: StateFlow<SignInState> = model.state

    init {
        model.start()
    }

    fun onIntercept(url: String) = model.onIntercept(url)

    fun onBrowserFailed() = model.onBrowserFailed()
}

/** The preview browser's state holder: [PreviewBrowserModel] in the screen's scope. */
class PreviewBrowserViewModel(
    repository: SessionRepository,
    sessionId: String,
    previewId: String,
    bridgeOrigin: WebOrigin,
) : ViewModel() {
    private val model = PreviewBrowserModel(repository, sessionId, previewId, bridgeOrigin, viewModelScope)

    val state: StateFlow<PreviewState> = model.state

    init {
        model.start()
    }

    fun onBrowserFailed() = model.onBrowserFailed()
}
