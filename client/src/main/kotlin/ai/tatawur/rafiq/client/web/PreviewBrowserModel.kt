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
     * @property expiresAtMs when the ticket lapses, in milliseconds since the Unix epoch. A ticket not loaded by
     *   then is asked for again.
     */
    class Open(
        val preview: NoticeDetail.Preview,
        val ticketUrl: String,
        val policy: PreviewNavigationPolicy,
        val expiresAtMs: Long = Long.MAX_VALUE,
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

    /** The page could not load, or the browser stopped. [PreviewBrowserModel.retry] asks for a new ticket. */
    FAILED,
    ;

    /** True when asking your server for a new ticket may open the preview. */
    val retryable: Boolean
        get() = this == OFFLINE || this == FAILED
}

/**
 * The state holder behind the preview browser (ADR 0015). It never opens the preview's announced URL: it asks
 * your server for a ticketed URL with [SessionRepository.openPreview] and opens that, only when it is on the
 * announced `https` origin. A preview that ends while it is open closes the browser.
 *
 * It asks for a ticket only while the browser is on screen, between [resume] and [onBrowserLeft], so a preview
 * left in the back stack spends no tickets.
 *
 * @param bridgeOrigin your server's origin, which the browser blocks. The screen does not open without one.
 * @param path where in the preview every ticket lands (see [previewPath]): the path you typed or tapped.
 * @param nowMs the phone's clock in milliseconds since the Unix epoch, to tell a lapsed ticket.
 */
class PreviewBrowserModel(
    private val repository: SessionRepository,
    private val sessionId: String,
    private val previewId: String,
    private val bridgeOrigin: WebOrigin,
    private val scope: CoroutineScope,
    private val path: String = ROOT_PATH,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val current = MutableStateFlow<PreviewState>(PreviewState.Loading)

    val state: StateFlow<PreviewState> = current.asStateFlow()

    private var asked = false

    // Set by resume and cleared by onBrowserLeft. The collector asks for a ticket only while it is set.
    private var onScreen = false

    // The preview as last seen in the session, so a fresh ticket can be asked for without a new event.
    private var seen: Pair<NoticeDetail.Preview, String>? = null

    /** Follows the session, and asks for a ticket the first time the preview is found open while on screen. */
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
                seen = if (preview != null && announced != null) preview to announced else null
                when {
                    preview == null || announced == null -> close(PreviewClosed.ENDED)
                    onScreen && !asked -> ask(preview, announced)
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
                when (val result = repository.openPreview(previewId, path)) {
                    is CommandResult.Ok -> {
                        val ticketUrl = result.value.url
                        PreviewNavigationPolicy
                            .forTicket(announcedUrl, ticketUrl, bridgeOrigin)
                            ?.let { PreviewState.Open(preview, ticketUrl, it, result.value.expiresAtMs) }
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

    /**
     * The browser left the screen, for example when the activity was recreated on a fold. Its ticket was spent
     * on the first load, so the state goes back to loading and [resume] asks for a new one. Nothing is asked
     * here, so a screen that is closing for good costs no ticket.
     */
    fun onBrowserLeft() {
        onScreen = false
        if (current.value is PreviewState.Open) {
            current.value = PreviewState.Loading
            asked = false
        }
    }

    /**
     * The browser is on screen. Asks for a ticket when there is none yet, when [onBrowserLeft] spent the last one,
     * or when the one waiting to be loaded has lapsed.
     */
    fun resume() {
        onScreen = true
        val open = current.value as? PreviewState.Open
        if (open != null && nowMs() >= open.expiresAtMs) {
            current.value = PreviewState.Loading
            asked = false
        }
        askIfWaiting()
    }

    /** The page could not load or its renderer died. */
    fun onBrowserFailed() = close(PreviewClosed.FAILED)

    /**
     * The main frame got an HTTP error for [url]. When that is the ticket load, your server refused the ticket,
     * for example because it lapsed on the way, and the preview closes with a retry. An error page from the
     * preview itself is the preview's own business and stays on screen.
     */
    fun onMainFrameHttpError(url: String) {
        val open = current.value as? PreviewState.Open ?: return
        if (isTicketLoad(url, open.ticketUrl)) close(PreviewClosed.FAILED)
    }

    /** Asks for a new ticket after a failure that [PreviewClosed.retryable] allows. */
    fun retry() {
        val closed = current.value as? PreviewState.Closed ?: return
        if (!closed.reason.retryable) return
        current.value = PreviewState.Loading
        asked = false
        askIfWaiting()
    }

    private fun askIfWaiting() {
        val (preview, announced) = seen ?: return
        if (onScreen && !asked && current.value == PreviewState.Loading) ask(preview, announced)
    }

    private fun close(reason: PreviewClosed) {
        current.update { state -> if (state is PreviewState.Closed) state else PreviewState.Closed(reason) }
    }
}

/** True when [url] is the load of [ticketUrl]: the same origin and path. The query holds the ticket. */
internal fun isTicketLoad(
    url: String,
    ticketUrl: String,
): Boolean {
    val loaded = WebUrl.parse(url)
    val ticket = WebUrl.parse(ticketUrl)
    return loaded?.origin != null && ticket != null && loaded.origin == ticket.origin && loaded.path == ticket.path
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
