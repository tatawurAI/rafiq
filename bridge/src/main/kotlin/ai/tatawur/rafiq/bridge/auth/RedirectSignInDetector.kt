package ai.tatawur.rafiq.bridge.auth

/**
 * A localhost-redirect sign-in found in command output: a public https page whose `redirect_uri` sends your
 * browser back to a tool waiting on a loopback port of your server.
 *
 * @property provider who you sign in to: a known provider's name, or the page's host name.
 * @property url the sign-in URL as printed.
 */
class RedirectSighting(
    val provider: String,
    val url: String,
) {
    // The URL can carry a PKCE challenge and a state. It goes to the event and nowhere else.
    override fun toString(): String = "RedirectSighting(provider=$provider)"
}

/**
 * Finds a localhost-redirect sign-in in the text a command prints, for ACP sessions. Tools that sign in this way
 * print a URL such as `https://accounts.example.com/o/oauth2/auth?...&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2F`
 * and wait for the browser to come back.
 *
 * It finds only what [AuthFlows.openRedirect] would accept anyway: an https URL on a public host name that carries
 * one loopback http `redirect_uri` with a port. The first such URL wins. A URL broken over two lines is not joined:
 * ACP agents report output as text, not as a terminal shows it. Tmux sessions do not use this (ADR 0015).
 */
object RedirectSignInDetector {
    /** The sign-in in [text], a command's output, or null when there is none. */
    fun detect(text: String): RedirectSighting? =
        terminalLines(text)
            .asSequence()
            .flatMap { line -> URL.findAll(line).map { it.value.trimEnd { char -> char in URL_TRAILING } } }
            .firstNotNullOfOrNull { url ->
                val page = SignInPage.parse(url)
                if (page != null && CallbackUrlPolicy.signInCallback(url) != null) {
                    RedirectSighting(page.provider ?: page.host, url)
                } else {
                    null
                }
            }

    private const val URL_TRAILING = ".,;:!?)]}>*"
    private val URL = Regex("""(?i)\bhttps://[^\s<>"'`]+""")
}
