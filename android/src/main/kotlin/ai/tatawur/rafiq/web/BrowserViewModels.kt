package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.web.PreviewBrowserModel
import ai.tatawur.rafiq.client.web.PreviewState
import ai.tatawur.rafiq.client.web.SignInBrowserModel
import ai.tatawur.rafiq.client.web.SignInState
import ai.tatawur.rafiq.client.web.WebOrigin
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow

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

/** The preview browser's state holder: [PreviewBrowserModel] in the screen's scope, landing at [path]. */
class PreviewBrowserViewModel(
    repository: SessionRepository,
    sessionId: String,
    previewId: String,
    bridgeOrigin: WebOrigin,
    path: String,
) : ViewModel() {
    private val model = PreviewBrowserModel(repository, sessionId, previewId, bridgeOrigin, viewModelScope, path)

    val state: StateFlow<PreviewState> = model.state

    init {
        model.start()
    }

    fun onBrowserFailed() = model.onBrowserFailed()

    fun onBrowserLeft() = model.onBrowserLeft()

    fun resume() = model.resume()

    fun onMainFrameHttpError(url: String) = model.onMainFrameHttpError(url)

    fun retry() = model.retry()
}
