package ai.tatawur.rafiq.client.web

import java.net.URLDecoder

/**
 * The parts of a URL the in-app browsers decide on: scheme, host, port, path, query and whether it carries user
 * info. Parsing is strict and small on purpose. Anything it cannot read with certainty returns null from [parse],
 * and the policies block a URL that does not parse.
 *
 * @property scheme lower case, without the colon.
 * @property host the canonical host (see [canonicalHost]): lower case, no trailing dot, IDN as ASCII, an IPv4
 *   address in any spelling as a dotted quad, an IPv6 address compressed in brackets. Null for a URL with no
 *   authority (`about:blank`, `javascript:...`). Origins and every host rule compare this form.
 * @property rawHost the host as written, lower case only. The sign-in callback must name one of the three
 *   loopback hosts exactly as written, because your server compares the string it receives.
 * @property port the port written in the URL, or null when none was written.
 * @property path the path as written, from the first `/` up to `?` or `#`. Empty when there is none.
 * @property query the query as written, without the `?`, or null when there is none.
 */
data class WebUrl(
    val scheme: String,
    val host: String?,
    val port: Int?,
    val hasUserInfo: Boolean,
    val rawHost: String? = host,
    val path: String = "",
    val query: String? = null,
) {
    /** The port a connection would use: the written one, or the scheme's default. Null for other schemes. */
    val effectivePort: Int?
        get() = port ?: defaultPort(scheme)

    /** The web origin of this URL, or null when it has none the browsers compare (not http or https). */
    val origin: WebOrigin?
        get() {
            val host = host ?: return null
            val port = effectivePort ?: return null
            return if (scheme == HTTP || scheme == HTTPS) WebOrigin(scheme, host, port) else null
        }

    /** Every value of query parameter [name], decoded. Null when the query cannot be decoded. */
    fun queryValues(name: String): List<String>? =
        runCatching {
            query
                .orEmpty()
                .split('&')
                .filter { it.isNotEmpty() }
                .map { it.split('=', limit = 2) }
                .filter { decode(it[0]) == name }
                .map { decode(it.getOrElse(1) { "" }) }
        }.getOrNull()

    companion object {
        /** Reads [raw], or returns null when it is not a URL this parser is sure about. */
        fun parse(raw: String): WebUrl? {
            val colon = raw.indexOf(':')
            val scheme = if (isPlausible(raw) && colon > 0) raw.substring(0, colon).lowercase() else null
            if (scheme == null || !SCHEME.matches(scheme)) return null
            val rest = raw.substring(colon + 1)
            // No authority: `about:blank`, `javascript:...`, `mailto:...`. The scheme alone decides.
            return if (rest.startsWith("//")) withAuthority(scheme, rest) else WebUrl(scheme, null, null, false)
        }

        // A canonical URL from the WebView has no space, control character or backslash. Their presence means
        // someone is playing games with a parser, so the URL is refused rather than read one way or another.
        private fun isPlausible(raw: String): Boolean =
            raw.isNotEmpty() && raw.length <= MAX_URL_LENGTH && raw.none { it <= ' ' || it == DEL || it == '\\' }

        @Suppress("ReturnCount") // One early return per part that does not parse.
        private fun withAuthority(
            scheme: String,
            rest: String,
        ): WebUrl? {
            val end = rest.indexOfAny(charArrayOf('/', '?', '#'), startIndex = 2).takeIf { it >= 0 } ?: rest.length
            val authority = rest.substring(2, end)
            val at = authority.lastIndexOf('@')
            val split = splitHostAndPort(if (at >= 0) authority.substring(at + 1) else authority)
            val written = split?.first?.takeUnless { '%' in it }?.lowercase() ?: return null
            // `file:///etc/passwd` has an empty host. It reads as no host, and the scheme decides.
            val host = if (written.isEmpty()) null else canonicalHost(written) ?: return null
            val tail = rest.substring(end).substringBefore('#')
            return WebUrl(
                scheme = scheme,
                host = host,
                port = split.second,
                hasUserInfo = at >= 0,
                rawHost = written.ifEmpty { null },
                path = tail.substringBefore('?'),
                query = if ('?' in tail) tail.substringAfter('?') else null,
            )
        }

        private fun splitHostAndPort(hostAndPort: String): Pair<String, Int?>? {
            val bracketed = hostAndPort.startsWith("[")
            val colon = hostAndPort.indexOf(':')
            val hostEnd =
                when {
                    bracketed -> hostAndPort.indexOf(']') + 1
                    colon < 0 -> hostAndPort.length
                    else -> colon
                }
            val host = hostAndPort.substring(0, hostEnd)
            val after = hostAndPort.substring(hostEnd)
            val valid = (!bracketed || hostEnd > 0) && (after.isEmpty() || after.startsWith(":"))
            return if (valid) parsePort(after.removePrefix(":"))?.let { host to it.value } else null
        }

        /** The port in [text], wrapped so that "no port" and "not a port" differ. "host:" means the default. */
        private fun parsePort(text: String): Port? =
            when {
                text.isEmpty() -> Port(null)
                text.length > MAX_PORT_DIGITS || text.any { it !in '0'..'9' } -> null
                else -> text.toInt().takeIf { it in 0..MAX_PORT }?.let { Port(it) }
            }

        private class Port(
            val value: Int?,
        )

        private fun decode(text: String): String = URLDecoder.decode(text, Charsets.UTF_8)

        private fun defaultPort(scheme: String): Int? =
            when (scheme) {
                HTTPS -> HTTPS_PORT
                HTTP -> HTTP_PORT
                else -> null
            }
    }
}

/**
 * A web origin: scheme, host and port. Two URLs share an origin only when all three match, so a page on
 * one preview port is a different origin from a page on another port of the same host.
 */
data class WebOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    companion object {
        /** The origin of [url], or null when it has none (see [WebUrl.origin]). */
        fun of(url: String): WebOrigin? = WebUrl.parse(url)?.takeUnless { it.hasUserInfo }?.origin
    }
}

internal const val HTTP = "http"
internal const val HTTPS = "https"
private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443
private const val MAX_PORT = 65535
private const val MAX_PORT_DIGITS = 5
private const val DEL = '\u007f'

// Long enough for any real sign-in redirect. The bridge refuses callbacks over 4096 characters anyway.
private const val MAX_URL_LENGTH = 16 * 1024
private val SCHEME = Regex("[a-z][a-z0-9+.-]*")
