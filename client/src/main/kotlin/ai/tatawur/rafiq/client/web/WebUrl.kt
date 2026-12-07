package ai.tatawur.rafiq.client.web

import java.net.IDN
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
 * The one spelling of [host] every rule compares, or null when it is not a host at all.
 *
 * - Lower case, with every trailing dot removed: `Box.ts.net.` and `box.ts.net..` are `box.ts.net`.
 * - An internationalised name in its ASCII (punycode) form.
 * - An IPv4 address in any spelling browsers accept (`2130706433`, `0x7f.1`, `127.1`) as a dotted quad.
 * - An IPv6 address compressed, in brackets: `[0::1]` and `[::01]` are `[::1]`, `[::127.0.0.1]` is `[::7f00:1]`.
 */
fun canonicalHost(host: String): String? {
    val lower = host.lowercase()
    if (lower.startsWith("[")) {
        val inner = lower.removePrefix("[").removeSuffix("]").takeIf { lower.endsWith("]") } ?: return null
        return parseIpv6(inner)?.let { "[${formatIpv6(it)}]" }
    }
    val name = lower.trimEnd('.')
    if (name.isEmpty()) return null
    parseIpv4Number(name)?.let { return formatIpv4(it) }
    val ascii = runCatching { IDN.toASCII(name, IDN.ALLOW_UNASSIGNED) }.getOrNull() ?: return null
    return ascii.lowercase().trimEnd('.').ifEmpty { null }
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
 * `127.0.0.0/8` in any IPv4 spelling, `0.0.0.0`, and the IPv6 loopback and unspecified addresses, plain or
 * IPv4-mapped. Used to block requests that would probe services on your phone.
 */
internal fun isLoopbackHost(host: String): Boolean {
    val name = canonicalHost(host) ?: return false
    val ipv4 = ipv4Of(name)
    return when {
        name == "localhost" || name.endsWith(".localhost") -> true
        ipv4 != null -> ipv4 ushr IPV4_FIRST_OCTET_SHIFT == LOOPBACK_FIRST_OCTET || ipv4 == 0L
        else -> false
    }
}

/**
 * True for a host that is not a public name on the internet: any IP literal, a single-label name, and the
 * names of local and private networks (`.local`, `.internal`, `.home.arpa`, `.lan`) and of tailnets
 * (`.ts.net`). The browsers do not let a page reach these, so a sign-in page or a preview cannot probe your
 * phone's network or your tailnet.
 */
internal fun isPrivateNetworkHost(host: String): Boolean {
    val name = canonicalHost(host) ?: return true
    return name.startsWith("[") ||
        // A numeric last label is never a public name. Browsers read it as an IPv4 address or refuse it.
        parseIpv4Part(name.substringAfterLast('.')) != null ||
        '.' !in name ||
        PRIVATE_SUFFIXES.any { name == it.removePrefix(".") || name.endsWith(it) }
}

private val PRIVATE_SUFFIXES = listOf(".local", ".internal", ".home.arpa", ".lan", ".ts.net")

/** The hosts a sign-in callback may name, exactly as ADR 0015 lists them. */
internal val CALLBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

/**
 * The IPv4 address [canonical] stands for: a dotted quad, or an IPv6 address that maps or embeds one
 * (`::ffff:a.b.c.d`, `::a.b.c.d`). The IPv6 loopback and unspecified addresses read as 127.0.0.1 and 0.0.0.0,
 * so one check covers both families. Null for a name.
 */
@Suppress("MagicNumber") // Byte positions in an IPv6 address.
private fun ipv4Of(canonical: String): Long? {
    if (!canonical.startsWith("[")) return parseIpv4Number(canonical)
    val bytes = parseIpv6(canonical.removePrefix("[").removeSuffix("]")) ?: return null
    val head = bytes.copyOfRange(0, 10).all { it == 0.toByte() }
    val mapped = head && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
    val compatible = head && bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
    val tail = (12 until 16).fold(0L) { acc, i -> (acc shl 8) or (bytes[i].toLong() and 0xff) }
    return when {
        compatible && tail == 1L -> LOOPBACK_IPV4
        mapped || compatible -> tail
        else -> null
    }
}

/** Reads an IPv6 address without brackets, `::` compression and a dotted IPv4 tail included, as 16 bytes. */
@Suppress("ReturnCount", "MagicNumber")
internal fun parseIpv6(text: String): ByteArray? {
    if (text.isEmpty() || text.count { it == ':' } > 7 + 1 || "%" in text) return null
    val halves = text.split("::")
    if (halves.size > 2) return null
    val head = groupsOf(halves[0]) ?: return null
    val tail = if (halves.size == 2) groupsOf(halves[1]) ?: return null else emptyList()
    val missing = 8 - head.size - tail.size
    if ((halves.size == 2 && missing < 1) || (halves.size == 1 && missing != 0)) return null
    val groups = head + List(missing) { 0 } + tail
    return ByteArray(16) { i -> (groups[i / 2] shr (if (i % 2 == 0) 8 else 0) and 0xff).toByte() }
}

@Suppress("ReturnCount", "MagicNumber")
private fun groupsOf(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    val pieces = part.split(':')
    val last = pieces.last()
    val dotted = '.' in last
    val hex = if (dotted) pieces.dropLast(1) else pieces
    val groups = hex.map { piece -> piece.takeIf { it.length in 1..4 }?.toIntOrNull(16) ?: return null }
    if (!dotted) return groups
    val quad = last.split('.')
    if (quad.size != 4 || quad.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } }) return null
    val bytes = quad.map { it.toInt() }.takeIf { b -> b.all { it <= 255 } } ?: return null
    return groups + listOf((bytes[0] shl 8) or bytes[1], (bytes[2] shl 8) or bytes[3])
}

/** RFC 5952 text: lower-case hex without leading zeros, the longest run of two or more zero groups as `::`. */
@Suppress("MagicNumber")
private fun formatIpv6(bytes: ByteArray): String {
    val groups = (0 until 8).map { ((bytes[2 * it].toInt() and 0xff) shl 8) or (bytes[2 * it + 1].toInt() and 0xff) }
    var bestStart = -1
    var bestLength = 1
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLength) {
                bestStart = i
                bestLength = j - i
            }
            i = j
        } else {
            i++
        }
    }
    val text = groups.map { it.toString(16) }
    if (bestStart < 0) return text.joinToString(":")
    val before = text.subList(0, bestStart).joinToString(":")
    val after = text.subList(bestStart + bestLength, 8).joinToString(":")
    return "$before::$after"
}

@Suppress("MagicNumber")
private fun formatIpv4(value: Long): String =
    (3 downTo 0).joinToString(".") { ((value shr (8 * it)) and 0xff).toString() }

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
private const val LOOPBACK_IPV4 = 0x7f000001L

// Long enough for any real sign-in redirect. The bridge refuses callbacks over 4096 characters anyway.
private const val MAX_URL_LENGTH = 16 * 1024
private val SCHEME = Regex("[a-z][a-z0-9+.-]*")
