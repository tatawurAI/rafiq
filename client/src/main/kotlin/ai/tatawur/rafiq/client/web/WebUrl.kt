package ai.tatawur.rafiq.client.web

/**
 * The parts of a URL the in-app browsers decide on: scheme, host, port and whether it carries user info.
 * Parsing is strict and small on purpose. Anything it cannot read with certainty returns null from [parse],
 * and the policies block a URL that does not parse.
 *
 * @property scheme lower case, without the colon.
 * @property host lower case, with brackets kept around an IPv6 literal, or null for a URL with no authority
 *   (`about:blank`, `javascript:...`).
 * @property port the port written in the URL, or null when none was written.
 */
data class WebUrl(
    val scheme: String,
    val host: String?,
    val port: Int?,
    val hasUserInfo: Boolean,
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

    companion object {
        /** Reads [raw], or returns null when it is not a URL this parser is sure about. */
        @Suppress("ReturnCount") // One early return per rule reads better than a nested chain.
        fun parse(raw: String): WebUrl? {
            if (raw.isEmpty() || raw.length > MAX_URL_LENGTH) return null
            // A canonical URL from the WebView has neither. Their presence means someone is playing games.
            if (raw.any { it <= ' ' || it == DEL || it == '\\' }) return null
            val colon = raw.indexOf(':')
            if (colon <= 0) return null
            val scheme = raw.substring(0, colon).lowercase()
            if (!SCHEME.matches(scheme)) return null
            val rest = raw.substring(colon + 1)
            if (!rest.startsWith("//")) return WebUrl(scheme, host = null, port = null, hasUserInfo = false)
            val authorityEnd =
                rest.indexOfAny(charArrayOf('/', '?', '#'), startIndex = 2).let {
                    if (it <
                        0
                    ) {
                        rest.length
                    } else {
                        it
                    }
                }
            val authority = rest.substring(2, authorityEnd)
            val at = authority.lastIndexOf('@')
            val hostAndPort = if (at >= 0) authority.substring(at + 1) else authority
            val (host, port) = splitHostAndPort(hostAndPort) ?: return null
            if ('%' in host || '@' in host) return null
            // `file:///etc/passwd` has an empty host. It reads as no host, and the scheme decides.
            return WebUrl(scheme, host.lowercase().ifEmpty { null }, port, hasUserInfo = at >= 0)
        }

        private fun splitHostAndPort(hostAndPort: String): Pair<String, Int?>? {
            val portText: String?
            val host: String
            if (hostAndPort.startsWith("[")) {
                val close = hostAndPort.indexOf(']')
                if (close < 0) return null
                host = hostAndPort.substring(0, close + 1)
                val after = hostAndPort.substring(close + 1)
                portText =
                    when {
                        after.isEmpty() -> null
                        after.startsWith(":") -> after.substring(1)
                        else -> return null
                    }
            } else {
                val colon = hostAndPort.indexOf(':')
                if (colon >= 0 && hostAndPort.indexOf(':', colon + 1) >= 0) return null
                host = if (colon < 0) hostAndPort else hostAndPort.substring(0, colon)
                portText = if (colon < 0) null else hostAndPort.substring(colon + 1)
            }
            // "host:" with nothing after the colon means the default port, as browsers read it.
            if (portText.isNullOrEmpty()) return host to null
            if (portText.length > MAX_PORT_DIGITS || portText.any { it !in '0'..'9' }) return null
            val port = portText.toInt()
            return if (port in 0..MAX_PORT) host to port else null
        }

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

/**
 * True for any host that reaches the device it runs on: `localhost` and its subdomains, the whole of
 * `127.0.0.0/8` in any IPv4 spelling, `0.0.0.0`, and the IPv6 loopback, unspecified and IPv4-mapped
 * loopback addresses. Used to block requests that would probe services on your phone.
 */
internal fun isLoopbackHost(host: String): Boolean {
    val name = host.lowercase().trimEnd('.')
    if (name == "localhost" || name.endsWith(".localhost")) return true
    if (name.startsWith("[")) return isLoopbackIpv6(name.removePrefix("[").removeSuffix("]"))
    val ipv4 = parseIpv4Number(name) ?: return false
    return ipv4 ushr IPV4_FIRST_OCTET_SHIFT == LOOPBACK_FIRST_OCTET || ipv4 == 0L
}

/** The hosts a sign-in callback may name, exactly as ADR 0015 lists them. */
internal val CALLBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

private fun isLoopbackIpv6(address: String): Boolean {
    val compact = address.lowercase()
    if (compact == "::1" || compact == "::" || compact == "0:0:0:0:0:0:0:1" || compact == "0:0:0:0:0:0:0:0") {
        return true
    }
    // IPv4-mapped and IPv4-compatible forms of a loopback address, in dotted or hex spelling.
    val mapped = compact.removePrefix("::ffff:").removePrefix("0:0:0:0:0:ffff:")
    if (mapped != compact) {
        parseIpv4Number(mapped)?.let { return it ushr IPV4_FIRST_OCTET_SHIFT == LOOPBACK_FIRST_OCTET }
        return mapped.startsWith("7f")
    }
    return false
}

/**
 * Reads an IPv4 address the way browsers do, so `2130706433`, `0x7f.1`, `127.1` and `017700000001` are all
 * seen for what they are: one to four parts, each decimal, hex (`0x`) or octal (leading `0`), the last part
 * filling the remaining bytes. Null when [name] is not such a number.
 */
@Suppress("ReturnCount", "MagicNumber") // Byte arithmetic, one rule per line.
internal fun parseIpv4Number(name: String): Long? {
    val parts = name.removeSuffix(".").split('.')
    if (parts.isEmpty() || parts.size > 4) return null
    val values = parts.map { parseIpv4Part(it) ?: return null }
    val leading = values.dropLast(1)
    if (leading.any { it > 255 }) return null
    val last = values.last()
    val lastBytes = 4 - leading.size
    if (last >= 1L shl (8 * lastBytes)) return null
    var result = 0L
    leading.forEachIndexed { index, value -> result = result or (value shl (8 * (3 - index))) }
    return result or last
}

@Suppress("ReturnCount", "MagicNumber")
private fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    val (digits, radix) =
        when {
            part.startsWith("0x") || part.startsWith("0X") -> part.substring(2) to 16
            part.length > 1 && part.startsWith("0") -> part.substring(1) to 8
            else -> part to 10
        }
    if (digits.isEmpty()) return if (radix == 16) 0L else null
    if (digits.length > 12) return null
    return digits.toLongOrNull(radix)?.takeIf { it >= 0 }
}

internal const val HTTP = "http"
internal const val HTTPS = "https"
private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443
private const val MAX_PORT = 65535
private const val MAX_PORT_DIGITS = 5
private const val DEL = '\u007f'
private const val IPV4_FIRST_OCTET_SHIFT = 24
private const val LOOPBACK_FIRST_OCTET = 127L

// Long enough for any real sign-in redirect. The bridge refuses callbacks over 4096 characters anyway.
private const val MAX_URL_LENGTH = 16 * 1024
private val SCHEME = Regex("[a-z][a-z0-9+.-]*")
