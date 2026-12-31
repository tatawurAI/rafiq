package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the app shows about a link you tapped, from the tap until it opens or you close it.
 *
 * Every state keeps [url], the link as tapped, for Copy only, and never prints it. The screen shows it only in
 * [Confirm] for a [LinkTarget.PublicPage], where the real target is what you are asked to confirm. A refusal
 * never shows it.
 */
sealed interface LinkPrompt {
    val url: String

    /** Asks before [target] opens. */
    data class Confirm(
        override val url: String,
        val target: LinkTarget,
    ) : LinkPrompt {
        // The target prints redacted too: every kind that holds a URL or a path hides it.
        override fun toString(): String = "Confirm(url=<redacted>, target=$target)"
    }

    /** Your server is starting the sign-in of [target]. */
    data class Opening(
        override val url: String,
        val target: LinkTarget,
    ) : LinkPrompt {
        override fun toString(): String = "Opening(url=<redacted>, target=$target)"
    }

    /** The link is not opened, for [reason]. Copy is offered. */
    data class Refused(
        override val url: String,
        val reason: LinkRefusal,
    ) : LinkPrompt {
        override fun toString(): String = "Refused(url=<redacted>, reason=$reason)"
    }

    /** Your phone could not open the link it was asked to. The screen says so without the URL. */
    data class CouldNotOpen(
        override val url: String,
    ) : LinkPrompt {
        override fun toString(): String = "CouldNotOpen(url=<redacted>)"
    }

    /**
     * [target] asks your server to act, a sign-in or a preview, while the chat on screen may be behind it (ADR 0025).
     * Nothing was sent. The prompt offers Copy and Close; tapping the link again once the chat has caught up asks
     * again.
     */
    data class CatchingUp(
        override val url: String,
        val target: LinkTarget,
    ) : LinkPrompt {
        override fun toString(): String = "CatchingUp(url=<redacted>, target=$target)"
    }

    /** Your server did not start the sign-in, for [problem]. */
    data class NotOpened(
        override val url: String,
        val problem: LinkProblem,
    ) : LinkPrompt {
        override fun toString(): String = "NotOpened(url=<redacted>, problem=$problem)"
    }
}

/** True when this prompt's link is a sign-in, whose URL carries the flow's state: copy it as sensitive. */
val LinkPrompt.holdsSignIn: Boolean
    get() =
        when (this) {
            is LinkPrompt.Confirm -> target is LinkTarget.RedirectSignIn
            is LinkPrompt.Opening, is LinkPrompt.NotOpened -> true
            is LinkPrompt.Refused -> reason == LinkRefusal.AMBIGUOUS_SIGN_IN
            is LinkPrompt.CouldNotOpen -> false
            is LinkPrompt.CatchingUp -> target is LinkTarget.RedirectSignIn
        }

/** Why your server did not start a sign-in a link asked for. None of these repeats the URL. */
sealed interface LinkProblem {
    /** Your server refused the sign-in, for [refusal]. */
    data class SignInRefused(
        val refusal: SignInRefusal,
    ) : LinkProblem

    /** Your server started it, but its card did not reach your phone in time, or ended at once. */
    data object NoCard : LinkProblem

    /** No connection to your server. Nothing was sent. */
    data object Offline : LinkProblem

    /** Too many tries from this phone. Wait a moment. */
    data object RateLimited : LinkProblem

    /** Anything else your server answered. */
    data object Failed : LinkProblem
}

/** A link to put on the clipboard. [sensitive] asks the clipboard to hide it, since it carries a sign-in. */
data class LinkCopy(
    val url: String,
    val sensitive: Boolean,
) {
    override fun toString(): String = "LinkCopy(url=<redacted>, sensitive=$sensitive)"
}

/** The prompt a tap on [url] shows: why it is refused, or what it opens. */
private fun promptFor(
    url: String,
    bridgeHost: String?,
): LinkPrompt =
    when (val target = classifyLink(url, bridgeHost)) {
        is LinkTarget.Refused -> LinkPrompt.Refused(url, target.reason)
        else -> LinkPrompt.Confirm(url, target)
    }

/** Where the screen must go once a link is opened. Each is sent once. */
sealed interface LinkOpen {
    /** Your phone's own browser, for a public page. */
    data class OutsideBrowser(
        val url: String,
    ) : LinkOpen {
        override fun toString(): String = "OutsideBrowser(url=<redacted>)"
    }

    /** The sign-in browser, for sign-in [authId] of this session. */
    data class SignIn(
        val authId: String,
    ) : LinkOpen
}

/**
 * The one way a link from a session's content opens (ADR 0017, part 2): Terminal and Chat both hand taps to
 * [onTap]. It classifies the link with [classifyLink], asks you to confirm, then opens it by kind:
 *
 * - a public page in your phone's own browser;
 * - a `localhost` port through [openPort], the same path as Open on a port card, which also handles a busy
 *   slot and a port that is not the session's. The preview opens at the link's own path;
 * - a sign-in with a loopback redirect through [SessionRepository.startSignIn], then the sign-in browser. That
 *   browser reads the sign-in from the session's events, so it opens only once the card has reached your phone,
 *   within [cardWait].
 *
 * @param bridgeHost your server's host, whose links are refused. Null before pairing.
 * @param openPort asks your server for a preview of a port of this session, and opens it at a path (see
 *   [previewPath]).
 * @param catchingUp true while the chat on screen may be behind your server (ADR 0025). A sign-in or a port link
 *   confirmed then asks your server for nothing and says why. A public page still opens: it asks nothing of it.
 */
class LinkOpener(
    private val repository: SessionRepository,
    private val sessionId: String,
    private val bridgeHost: String?,
    private val scope: CoroutineScope,
    private val openPort: (port: Int, path: String) -> Unit,
    private val cardWait: Duration = DEFAULT_CARD_WAIT,
    private val catchingUp: () -> Boolean = { false },
) {
    private val current = MutableStateFlow<LinkPrompt?>(null)

    // No replay, and the buffer serves only collectors present now: an open with no screen to carry it out is
    // dropped, never delivered later to a screen that did not ask for it.
    private val opened = MutableSharedFlow<LinkOpen>(extraBufferCapacity = 1, onBufferOverflow = DROP_OLDEST)
    private var starting: Job? = null

    /** The prompt on screen, or null for none. */
    val prompt: StateFlow<LinkPrompt?> = current.asStateFlow()

    /** Where to go, once per link opened, to the collector present at that moment. Collect while the screen shows. */
    val opens: Flow<LinkOpen> = opened.asSharedFlow()

    /**
     * A tap on [url] in the Terminal or in Chat. Replaces a prompt still waiting for you. While a sign-in is
     * starting, a tap is ignored: the "starting" prompt says to close it first.
     */
    fun onTap(url: String) {
        if (current.value is LinkPrompt.Opening) return
        current.value = promptFor(url, bridgeHost)
    }

    /**
     * A long-press on [url]: what to put on the clipboard. It opens nothing, starts nothing and leaves the prompt
     * as it is. The link is sensitive when a tap would have shown it as a sign-in, as the prompt's Copy does.
     */
    fun copyOf(url: String): LinkCopy = LinkCopy(url, sensitive = promptFor(url, bridgeHost).holdsSignIn)

    /** You confirmed the link on screen. */
    fun confirm() {
        val prompt = current.value as? LinkPrompt.Confirm ?: return
        val target = prompt.target
        if ((target is LinkTarget.LoopbackPort || target is LinkTarget.RedirectSignIn) && catchingUp()) {
            current.value = LinkPrompt.CatchingUp(prompt.url, target)
            return
        }
        when (target) {
            is LinkTarget.PublicPage -> {
                current.value = null
                opened.tryEmit(LinkOpen.OutsideBrowser(target.url))
            }

            is LinkTarget.LoopbackPort -> {
                current.value = null
                openPort(target.port, target.path)
            }

            is LinkTarget.RedirectSignIn -> {
                startSignIn(prompt)
            }

            is LinkTarget.Refused -> {
                current.value = LinkPrompt.Refused(prompt.url, target.reason)
            }
        }
    }

    /** Closes the prompt, and stops waiting for a sign-in it was starting. A request already sent opens nothing. */
    fun dismiss() {
        starting?.cancel()
        starting = null
        current.value = null
    }

    /**
     * Your phone could not open [url], which [opens] handed out. Says so, without the URL, unless you have tapped
     * another link since: its prompt stays. Confirming a page clears the prompt, so none is current until then.
     */
    fun openFailed(url: String) {
        current.compareAndSet(null, LinkPrompt.CouldNotOpen(url))
    }

    /** The session screen went away. Nothing it asked for opens later. */
    fun screenGone() = dismiss()

    private fun startSignIn(prompt: LinkPrompt.Confirm) {
        val target = prompt.target as? LinkTarget.RedirectSignIn ?: return
        val opening = LinkPrompt.Opening(prompt.url, target)
        current.value = opening
        starting?.cancel()
        starting =
            scope.launch {
                val (open, next) = signIn(prompt.url, target.url)
                // You closed it while waiting: nothing opens.
                if (current.value !== opening) return@launch
                current.value = next
                open?.let { opened.tryEmit(it) }
            }
    }

    private suspend fun signIn(
        url: String,
        signInUrl: String,
    ): Pair<LinkOpen?, LinkPrompt?> =
        when (val result = repository.startSignIn(sessionId, signInUrl)) {
            is CommandResult.Ok -> {
                when (val value = result.value) {
                    is SignInStart.Started -> {
                        afterCard(url, "auth:${value.authId}", LinkOpen.SignIn(value.authId))
                    }

                    is SignInStart.Refused -> {
                        null to
                            LinkPrompt.NotOpened(url, LinkProblem.SignInRefused(value.refusal))
                    }
                }
            }

            else -> {
                null to LinkPrompt.NotOpened(url, problemFor(result))
            }
        }

    /** [open] once the session shows the open card with [key], or a [LinkProblem.NoCard] prompt. */
    private suspend fun afterCard(
        url: String,
        key: String,
        open: LinkOpen,
    ): Pair<LinkOpen?, LinkPrompt?> {
        val shown =
            withTimeoutOrNull(cardWait) {
                repository.session(sessionId).first { session ->
                    session.timelines.values.any { items ->
                        items.any { it is TimelineItem.Notice && it.key == key && it.url != null }
                    }
                }
            }
        return if (shown != null) open to null else null to LinkPrompt.NotOpened(url, LinkProblem.NoCard)
    }

    private fun problemFor(result: CommandResult<*>): LinkProblem =
        when (result) {
            CommandResult.Offline -> LinkProblem.Offline
            is CommandResult.RateLimited -> LinkProblem.RateLimited
            else -> LinkProblem.Failed
        }

    private companion object {
        // Long enough for the event socket to deliver the card the bridge appended before it answered.
        val DEFAULT_CARD_WAIT = 10.seconds
    }
}
