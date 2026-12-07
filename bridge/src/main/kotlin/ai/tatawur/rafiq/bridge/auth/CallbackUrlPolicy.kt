package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.protocol.api.MAX_AUTH_CALLBACK_URL_CHARS

/**
 * Where a sign-in's final redirect may go, as the sign-in URL declared it in its `redirect_uri`.
 *
 * @property host `localhost`, `127.0.0.1` or `[::1]`, in lower case. The relay sends it as the `Host` header and
 *   never resolves it: the address to connect to comes from `SessionPorts`.
 * @property port the callback port the tool waits on.
 * @property path the callback path, raw as the URL carries it, `/` when the URL had none.
 * @property state the sign-in URL's `state` value, percent-decoded, or null when it had none.
 */
class CallbackSpec(
    val host: String,
    val port: Int,
    val path: String,
    val state: String?,
) {
    // The state is part of a credential exchange. Print only that there is one.
    override fun toString(): String =
        "CallbackSpec(host=$host, port=$port, state=${if (state == null) "none" else "set"})"
}

/**
 * What the relay may request: the path and query of a callback URL that passed [CallbackUrlPolicy.check].
 *
 * @property requestTarget the path and query exactly as the phone sent them, printable ASCII only, for the request
 *   line. It carries the authorization code.
 */
class CallbackRequest(
    val requestTarget: String,
) {
    // Carries the authorization code, so it never prints.
    override fun toString(): String = "CallbackRequest(<redacted>)"
}

/**
 * The strict rules of ADR 0015 for the two URLs of a localhost-redirect sign-in. Pure: no I/O, no DNS, no
 * `java.net.URI`, whose leniency is exactly what an attacker would aim at.
 *
 * - [signInCallback] reads the `redirect_uri` and `state` of a sign-in URL when the flow opens ("What the bridge
 *   opens", rules 2 and 4).
 * - [check] decides whether the redirect your phone caught may be sent to that callback ("What the bridge
 *   requests", rules 2 to 5).
 *
 * Both answer only yes or no. Neither says why, so a caller has nothing from the URL to put in a message.
 */
object CallbackUrlPolicy {
    /**
     * The callback a sign-in URL declares, or null when it declares none that the relay may serve: no single
     * `redirect_uri`, one that is not `http` to a loopback host on an explicit port, or more than one `state`.
     *
     * Rule 1 for the sign-in URL itself (https, public host name) is checked by [SignInPage.parse].
     */
    fun signInCallback(signInUrl: String): CallbackSpec? {
        if (signInUrl.length > MAX_AUTH_CALLBACK_URL_CHARS || !isPrintableAscii(signInUrl)) return null
        val query = signInUrl.substringBefore('#').substringAfter('?', "")
        val params = queryParams(query) ?: return null
        val redirect = params.singleOrNull { it.first == "redirect_uri" }?.second
        val states = params.filter { it.first == "state" }
        if (redirect == null || states.size > 1) return null
        val decoded = percentDecode(redirect) ?: return null
        val parsed = parseLoopback(decoded) ?: return null
        val state = states.singleOrNull()?.let { percentDecode(it.second) ?: return null }
        return CallbackSpec(parsed.host, parsed.port, parsed.path, state)
    }

    /**
     * The request to send for [url], the redirect your phone caught, or null when it must not be sent to [spec].
     *
     * Accepted only when all of these hold: at most [MAX_AUTH_CALLBACK_URL_CHARS] characters of printable ASCII
     * with no backslash and no fragment; the scheme is `http` in lower case; the host is `localhost`, `127.0.0.1`
     * or `[::1]` in any case, with no user info, no `%` and no trailing dot; the port is written out and equals
     * the callback port; the path equals the callback path byte for byte; no percent-encoded control character;
     * and, when the sign-in URL had a `state`, the query has exactly one `state` and it is equal.
     */
    fun check(
        url: String,
        spec: CallbackSpec,
    ): CallbackRequest? {
        if (url.length > MAX_AUTH_CALLBACK_URL_CHARS || !isPrintableAscii(url)) return null
        val parsed = parseLoopback(url) ?: return null
        if (parsed.port != spec.port || parsed.path != spec.path) return null
        val params = queryParams(parsed.query.orEmpty()) ?: return null
        if (spec.state != null) {
            val states = params.filter { it.first == "state" }
            val sent = states.singleOrNull()?.second?.let(::percentDecode)
            if (sent != spec.state) return null
        }
        val target = parsed.path + (parsed.query?.let { "?$it" } ?: "")
        return CallbackRequest(target)
    }

    private class Loopback(
        val host: String,
        val port: Int,
        val path: String,
        val query: String?,
    )

    /**
     * Splits an `http` URL to a loopback literal into its parts, or null when it is anything else. The host must
     * be one of [LOOPBACK_HOSTS] as a string, so every other spelling of an address (`2130706433`, `0x7f.1`,
     * `127.1`, `localhost.`, `[::ffff:127.0.0.1]`) fails here without being interpreted.
     */
    private fun parseLoopback(url: String): Loopback? {
        if (!isPrintableAscii(url) || '#' in url || !url.startsWith(SCHEME) || hasEncodedControl(url)) return null
        val rest = url.substring(SCHEME.length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val afterAuthority = rest.substring(authorityEnd)
        val (host, port) = hostAndPort(authority) ?: return null
        val rawPath = afterAuthority.substringBefore('?')
        val query = if ('?' in afterAuthority) afterAuthority.substringAfter('?') else null
        val path = rawPath.ifEmpty { "/" }
        return if (validPercentEscapes(path) && (query == null || validPercentEscapes(query))) {
            Loopback(host, port, path, query)
        } else {
            null
        }
    }

    /** The lower-case host and the port of `host:port`, or null for user info, a bad host or a missing port. */
    private fun hostAndPort(authority: String): Pair<String, Int>? {
        if ('@' in authority || '%' in authority) return null
        val separator = if (authority.startsWith("[")) authority.indexOf("]:") + 1 else authority.indexOf(':')
        if (separator <= 0) return null
        val host = authority.substring(0, separator).lowercase()
        val portText = authority.substring(separator + 1)
        val port = portText.takeIf { PORT.matches(it) }?.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
        // The port is compared as text too, so `:08080` is not taken for 8080.
        return if (host in LOOPBACK_HOSTS && port != null && port.toString() == portText) host to port else null
    }

    /** The query's `name=value` pairs, raw, or null for a malformed percent escape. Names are not decoded. */
    private fun queryParams(query: String): List<Pair<String, String>>? {
        if (query.isEmpty()) return emptyList()
        if (!validPercentEscapes(query)) return null
        return query.split('&').filter(String::isNotEmpty).map { it.substringBefore('=') to it.substringAfter('=', "") }
    }

    /** Decodes `%XX` escapes. `+` stays as it is. Null for a malformed escape or a decoded control character. */
    private fun percentDecode(text: String): String? {
        if (!validPercentEscapes(text)) return null
        val bytes = java.io.ByteArrayOutputStream()
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == '%') {
                bytes.write(text.substring(index + 1, index + ESCAPE_LENGTH).toInt(HEX))
                index += ESCAPE_LENGTH
            } else {
                bytes.write(char.code)
                index++
            }
        }
        val decoded = bytes.toString(Charsets.UTF_8)
        return decoded.takeIf { value -> value.none { it.isISOControl() } }
    }

    private fun validPercentEscapes(text: String): Boolean {
        var index = text.indexOf('%')
        while (index >= 0) {
            if (index + ESCAPE_LENGTH > text.length) return false
            if (!text.substring(index + 1, index + ESCAPE_LENGTH).all { it in HEX_DIGITS }) return false
            index = text.indexOf('%', index + 1)
        }
        return true
    }

    /** A percent-encoded control character (`%00` to `%1f`, `%7f`), which no callback needs. */
    private fun hasEncodedControl(text: String): Boolean = ENCODED_CONTROL.containsMatchIn(text)

    /** Visible ASCII only: no space, no control character, no backslash, nothing beyond ASCII. */
    private fun isPrintableAscii(text: String): Boolean = text.all { it in '!'..'~' && it != '\\' }

    private const val SCHEME = "http://"
    private const val MAX_PORT = 65_535
    private const val HEX = 16
    private const val ESCAPE_LENGTH = 3
    private const val HEX_DIGITS = "0123456789abcdefABCDEF"
    private val PORT = Regex("[0-9]{1,5}")
    private val ENCODED_CONTROL = Regex("(?i)%(?:[01][0-9a-f]|7f)")

    /** The only hosts a callback may name, compared as strings in lower case. */
    val LOOPBACK_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "[::1]")
}
