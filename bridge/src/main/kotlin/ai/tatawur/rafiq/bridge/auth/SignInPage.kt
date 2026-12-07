package ai.tatawur.rafiq.bridge.auth

import java.net.URI
import java.net.URISyntaxException

/**
 * A URL in command output that could be a sign-in page: a public https page, with the provider its address names.
 *
 * @property text the URL as printed.
 * @property host the host name, in lower case.
 * @property provider `GitHub`, `Microsoft`, `Google` or `AWS` for their device pages, or null for any other page.
 * @property userCode the code carried in the URL's `user_code` parameter, or null when it carries none.
 */
internal class SignInPage(
    val text: String,
    val host: String,
    val provider: String?,
    val userCode: String?,
) {
    companion object {
        /**
         * The page at [text], or null when it is not one a sign-in card may link to: not https, an IP address, a
         * port other than 443, a user name in the URL, or a host name that only resolves on your own network.
         */
        fun parse(text: String): SignInPage? {
            val uri =
                try {
                    URI(text)
                } catch (_: URISyntaxException) {
                    null
                }
            val host = uri?.host?.lowercase()?.trimEnd('.')
            return if (uri != null && host != null && isPublicHttps(uri, host)) {
                SignInPage(text, host, providerOf(host, uri), userCodeOf(uri))
            } else {
                null
            }
        }

        private fun isPublicHttps(
            uri: URI,
            host: String,
        ): Boolean =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port == HTTPS_PORT) &&
                isPublicHostName(host)

        /**
         * True for a name that resolves on the public internet: no IP literal, no single label, and none of the
         * names kept for local or private networks.
         */
        private fun isPublicHostName(host: String): Boolean {
            val labels = host.split('.')
            return labels.size >= 2 &&
                labels.all { HOST_LABEL.matches(it) } &&
                !labels.last().all(Char::isDigit) &&
                PRIVATE_SUFFIXES.none { host == it || host.endsWith(".$it") }
        }

        private fun providerOf(
            host: String,
            uri: URI,
        ): String? {
            val path = uri.path.orEmpty().trimEnd('/')
            val fragment = uri.rawFragment.orEmpty()
            return PAGES
                .firstOrNull { it.host.matches(host) && it.path.matches(path) && it.fragment.matches(fragment) }
                ?.provider
        }

        private fun userCodeOf(uri: URI): String? =
            uri.rawQuery
                ?.split('&')
                ?.firstOrNull { it.startsWith("user_code=") }
                ?.substringAfter('=')
                ?.uppercase()
    }
}

/** True for text that can be a real device code, not a placeholder such as `XXXX-XXXX` or `ABCD-1234`. */
internal fun isPlausibleCode(code: String): Boolean {
    val symbols = code.replace("-", "")
    return code.length <= MAX_CODE_CHARS &&
        symbols.length >= MIN_CODE_SYMBOLS &&
        symbols.toSet().size > 1 &&
        symbols !in PLACEHOLDER_CODES
}

/** A provider's device page: the host, path and fragment that name it. */
private class DevicePage(
    val provider: String,
    val host: Regex,
    val path: Regex = ANYTHING,
    val fragment: Regex = ANYTHING,
)

internal const val GITHUB = "GitHub"
private const val HTTPS_PORT = 443
private val ANYTHING = Regex(".*")

private val PAGES =
    listOf(
        DevicePage(GITHUB, Regex("""(www\.)?github\.com"""), Regex("/login/device.*")),
        DevicePage("Microsoft", Regex("""(www\.)?microsoft\.com|aka\.ms"""), Regex("(?i)/devicelogin")),
        DevicePage("Microsoft", Regex("""login\.microsoft\.com"""), Regex("/device")),
        DevicePage("Microsoft", Regex("""login\.microsoftonline\.com"""), Regex(".*/deviceauth")),
        DevicePage("Google", Regex("""(www\.)?google\.com"""), Regex("/device")),
        DevicePage("AWS", Regex("""device\.sso\.[a-z0-9-]+\.amazonaws\.com""")),
        DevicePage("AWS", Regex("""[a-z0-9-]+\.awsapps\.com"""), fragment = Regex(".*device.*")),
    )

/** The longest code, dashes included (ADR 0015). */
private const val MAX_CODE_CHARS = 16

/** The fewest letters and digits in a code. Real codes have 8 or 9, and shorter tokens are too often words. */
private const val MIN_CODE_SYMBOLS = 6

private val PLACEHOLDER_CODES = setOf("ABCD1234", "ABCDEFGH", "12345678", "1234ABCD", "ABCDEF", "123456")

/** Names that only resolve on your own machine or network, including a tailnet's. */
private val PRIVATE_SUFFIXES =
    listOf(
        "localhost",
        "local",
        "localdomain",
        "internal",
        "intranet",
        "lan",
        "home",
        "home.arpa",
        "corp",
        "ts.net",
    )

private val HOST_LABEL = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")
