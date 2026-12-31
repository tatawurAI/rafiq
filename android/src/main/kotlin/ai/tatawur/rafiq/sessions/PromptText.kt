package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.web.LinkProblem
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.LinkTarget
import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.client.web.WebUrl
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/**
 * The words of the link prompt: a title, a sentence, and for a public page the URL you confirm.
 *
 * @property target the URL to show, only for a public page.
 */
internal class PromptText(
    val title: String,
    val body: String,
    val target: String? = null,
)

@Composable
internal fun promptText(prompt: LinkPrompt): PromptText =
    when (prompt) {
        is LinkPrompt.Confirm -> {
            confirmText(prompt.target)
        }

        is LinkPrompt.Opening -> {
            PromptText(signInTitle(prompt.target), stringResource(R.string.link_sign_in_starting))
        }

        is LinkPrompt.Refused -> {
            PromptText(stringResource(R.string.link_refused_title), stringResource(refusalText(prompt.reason)))
        }

        is LinkPrompt.CouldNotOpen -> {
            PromptText(stringResource(R.string.link_refused_title), stringResource(R.string.link_could_not_open))
        }

        is LinkPrompt.CatchingUp -> {
            PromptText(stringResource(R.string.link_refused_title), stringResource(R.string.link_catching_up))
        }

        is LinkPrompt.NotOpened -> {
            PromptText(stringResource(R.string.link_sign_in_failed_title), stringResource(problemText(prompt.problem)))
        }
    }

@Composable
private fun confirmText(target: LinkTarget): PromptText =
    when (target) {
        is LinkTarget.PublicPage -> {
            PromptText(
                stringResource(R.string.link_page_title),
                stringResource(R.string.link_page_body),
                target.url,
            )
        }

        is LinkTarget.LoopbackPort -> {
            PromptText(
                stringResource(R.string.link_port_title, target.port),
                if (target.path == ROOT_PATH) {
                    stringResource(R.string.link_port_body, target.port)
                } else {
                    // Plain text, as the link showed it. Your server checks the path again.
                    stringResource(R.string.link_port_path_body, target.port, target.path)
                },
            )
        }

        is LinkTarget.RedirectSignIn -> {
            PromptText(signInTitle(target), stringResource(R.string.link_sign_in_body))
        }

        is LinkTarget.Refused -> {
            PromptText(stringResource(R.string.link_refused_title), stringResource(refusalText(target.reason)))
        }
    }

// The host is read from the URL by the same parser the classifier used, never from the text drawn over a link.
@Composable
private fun signInTitle(target: LinkTarget): String =
    stringResource(
        R.string.link_sign_in_title,
        (target as? LinkTarget.RedirectSignIn)
            ?.url
            ?.let(WebUrl::parse)
            ?.host
            .orEmpty(),
    )

@StringRes
internal fun refusalText(reason: LinkRefusal): Int =
    when (reason) {
        LinkRefusal.MALFORMED -> R.string.link_refused_malformed
        LinkRefusal.SCHEME -> R.string.link_refused_scheme
        LinkRefusal.USER_INFO -> R.string.link_refused_user_info
        LinkRefusal.BRIDGE -> R.string.link_refused_bridge
        LinkRefusal.LOOPBACK -> R.string.link_refused_loopback
        LinkRefusal.PRIVATE_NETWORK -> R.string.link_refused_private_network
        LinkRefusal.CLEARTEXT -> R.string.link_refused_cleartext
        LinkRefusal.AMBIGUOUS_SIGN_IN -> R.string.link_refused_ambiguous_sign_in
        LinkRefusal.TOO_LONG -> R.string.link_refused_too_long
        LinkRefusal.PREVIEW_PATH -> R.string.link_refused_preview_path
    }

@StringRes
internal fun problemText(problem: LinkProblem): Int =
    when (problem) {
        is LinkProblem.SignInRefused -> signInRefusalText(problem.refusal)
        LinkProblem.NoCard -> R.string.link_sign_in_no_card
        LinkProblem.Offline -> R.string.link_sign_in_offline
        LinkProblem.RateLimited -> R.string.link_sign_in_rate_limited
        LinkProblem.Failed -> R.string.link_sign_in_failed
    }

@StringRes
private fun signInRefusalText(refusal: SignInRefusal): Int =
    when (refusal) {
        SignInRefusal.RELAY_OFF -> R.string.link_sign_in_relay_off
        SignInRefusal.PORTS_UNKNOWN -> R.string.link_sign_in_ports_unknown
        SignInRefusal.NOT_A_REDIRECT_SIGN_IN -> R.string.link_sign_in_not_redirect
        SignInRefusal.PORT_RESERVED -> R.string.link_sign_in_port_reserved
        SignInRefusal.PORT_NOT_LISTENING -> R.string.link_sign_in_port_not_listening
        SignInRefusal.PORT_NOT_IN_SESSION -> R.string.link_sign_in_port_not_in_session
        SignInRefusal.UNKNOWN -> R.string.link_sign_in_unknown
    }
