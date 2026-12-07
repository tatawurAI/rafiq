package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the preview browser shows. */
sealed interface PreviewState {
    /** Reading the preview and asking your server for a ticket. */
    data object Loading : PreviewState

    /**
     * The browser is open. [ticketUrl] is loaded once, and the ticket in it is spent by that load.
     *
     * @property preview label and port from your server, shown as plain text.
     */
    class Open(
        val preview: NoticeDetail.Preview,
        val ticketUrl: String,
        val policy: PreviewNavigationPolicy,
    ) : PreviewState {
        // Holds a ticket, so it must never print one.
        override fun toString(): String = "Open(preview=$preview)"
    }

    /** It did not open, or it closed. The screen says why. */
    data class Closed(
        val reason: PreviewClosed,
    ) : PreviewState
}

/** Why the preview browser is not showing the preview. */
enum class PreviewClosed {
    /** The preview ended: its port stopped listening, or its session ended. `preview_ended`. */
    ENDED,

    /** Your server has no preview with this id, for example after it restarted. `unknown_preview`, or a 404. */
    UNKNOWN,

    /** Your server answered with an address that is not the preview's own `https` origin. Nothing was loaded. */
    UNSAFE_URL,

    /** Your server is rate limiting this phone. */
    TOO_MANY,

    /** Your server could not be reached. */
    OFFLINE,

    /** The page could not load, or the browser stopped. */
    FAILED,
}

/**
 * The state holder behind the preview browser (ADR 0015). It never opens the preview's announced URL: it asks
 * your server for a ticketed URL with [SessionRepository.openPreview] and opens that, only when it is on the
 * announced `https` origin. A preview that ends while it is open closes the browser.
 *
 * @param bridgeOrigin your server's origin, which the browser blocks. The screen does not open without one.
 */
class PreviewBrowserModel(
    private val repository: SessionRepository,
    private val sessionId: String,
    private val previewId: String,
    private val bridgeOrigin: WebOrigin,
    private val scope: CoroutineScope,
) {
    private val current = MutableStateFlow<PreviewState>(PreviewState.Loading)

    val state: StateFlow<PreviewState> = current.asStateFlow()

    private var asked = false

    /** Follows the session, and asks for a ticket the first time the preview is found open. */
    fun start() {
        scope.launch {
            repository.session(sessionId).collect { session ->
                val notice =
                    session.timelines.values
                        .flatten()
                        .firstOrNull {
                            it is TimelineItem.Notice && it.key == "preview:$previewId"
                        } as? TimelineItem.Notice
                val preview = notice?.detail as? NoticeDetail.Preview
                val announced = notice?.url
                when {
                    preview == null || announced == null -> close(PreviewClosed.ENDED)
                    !asked -> ask(preview, announced)
                }
            }
        }
    }

    private fun ask(
        preview: NoticeDetail.Preview,
        announcedUrl: String,
    ) {
        asked = true
        scope.launch {
            val next =
                when (val result = repository.openPreview(previewId)) {
                    is CommandResult.Ok -> {
                        val ticketUrl = result.value.url
                        PreviewNavigationPolicy
                            .forTicket(announcedUrl, ticketUrl, bridgeOrigin)
                            ?.let { PreviewState.Open(preview, ticketUrl, it) }
                            ?: PreviewState.Closed(PreviewClosed.UNSAFE_URL)
                    }

                    else -> {
                        PreviewState.Closed(previewClosedFor(result))
                    }
                }
            // A preview_ended that arrived while the ticket was on its way wins.
            current.update { state -> if (state is PreviewState.Closed) state else next }
        }
    }

    /** The page could not load or its renderer died. */
    fun onBrowserFailed() = close(PreviewClosed.FAILED)

    private fun close(reason: PreviewClosed) {
        current.update { state -> if (state is PreviewState.Closed) state else PreviewState.Closed(reason) }
    }
}

/** Why the preview did not open, for each answer your server can give to `POST /previews/{id}/open`. */
internal fun previewClosedFor(result: CommandResult<*>): PreviewClosed =
    when (result) {
        is CommandResult.Failed -> {
            when (result.code) {
                PreviewErrorCodes.PREVIEW_ENDED -> PreviewClosed.ENDED
                PreviewErrorCodes.UNKNOWN_PREVIEW -> PreviewClosed.UNKNOWN
                PreviewErrorCodes.TOO_MANY_ATTEMPTS -> PreviewClosed.TOO_MANY
                else -> PreviewClosed.FAILED
            }
        }

        CommandResult.NotFound -> {
            PreviewClosed.UNKNOWN
        }

        CommandResult.Gone -> {
            PreviewClosed.ENDED
        }

        is CommandResult.RateLimited -> {
            PreviewClosed.TOO_MANY
        }

        CommandResult.Offline -> {
            PreviewClosed.OFFLINE
        }

        else -> {
            PreviewClosed.FAILED
        }
    }
