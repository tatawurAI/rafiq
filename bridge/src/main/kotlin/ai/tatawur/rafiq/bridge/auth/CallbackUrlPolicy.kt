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
        val params =
            signInUrl
                .takeIf { it.length <= MAX_AUTH_CALLBACK_URL_CHARS && isPrintableAscii(it) }
                ?.let { queryParams(it.substringBefore('#').substringAfter('?', "")) }
                .orEmpty()
        val redirect = params.singleOrNull { it.first == "redirect_uri" }?.second
        val states = params.filter { it.first == "state" }.map { percentDecode(it.second) }
        val parsed = redirect?.let(::percentDecode)?.let(::parseLoopback)
        return if (parsed != null && states.size <= 1 && states.none { it == null }) {
            CallbackSpec(parsed.host, parsed.port, parsed.path, states.singleOrNull())
        } else {
            null
        }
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
        val parsed =
            url
                .takeIf { it.length <= MAX_AUTH_CALLBACK_URL_CHARS }
                ?.let(::parseLoopback)
                ?.takeIf { it.port == spec.port && it.path == spec.path }
        val params = parsed?.let { queryParams(it.query.orEmpty()) }
        val states = params.orEmpty().filter { it.first == "state" }
        val stateMatches = spec.state == null || states.singleOrNull()?.second?.let(::percentDecode) == spec.state
        return if (parsed != null && params != null && stateMatches) {
            CallbackRequest(parsed.path + (parsed.query?.let { "?$it" } ?: ""))
        } else {
            null
        }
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
        val wellFormed =
            isPrintableAscii(url) && '#' !in url && url.startsWith(SCHEME) &&
                !ENCODED_CONTROL.containsMatchIn(url) && !BAD_ESCAPE.containsMatchIn(url)
        val rest = url.removePrefix(SCHEME)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val afterAuthority = rest.substring(authorityEnd)
        val hostPort = if (wellFormed) hostAndPort(rest.substring(0, authorityEnd)) else null
        return hostPort?.let { (host, port) ->
            val query = if ('?' in afterAuthority) afterAuthority.substringAfter('?') else null
            Loopback(host, port, afterAuthority.substringBefore('?').ifEmpty { "/" }, query)
        }
    }

    /** The lower-case host and the port of `host:port`, or null for user info, a bad host or a missing port. */
    private fun hostAndPort(authority: String): Pair<String, Int>? {
        val separator = if (authority.startsWith("[")) authority.indexOf("]:") + 1 else authority.indexOf(':')
        val host = authority.substring(0, separator.coerceAtLeast(0)).lowercase()
        val portText = authority.substring(separator + 1)
        // The port is compared as text too, so `:08085` is not taken for 8085.
        val port =
            portText
                .takeIf { PORT.matches(it) }
                ?.toIntOrNull()
                ?.takeIf { it in 1..MAX_PORT && it.toString() == portText }
        // A host in the list has no `@` or `%`, so user info and escapes fail here.
        return if (separator > 0 && host in LOOPBACK_HOSTS && port != null) {
            host to port
        } else {
            null
        }
    }

    /** The query's raw `name=value` pairs, or null for a malformed escape or an escaped name. */
    private fun queryParams(query: String): List<Pair<String, String>>? {
        val params =
            query.split('&').filter(String::isNotEmpty).map { it.substringBefore('=') to it.substringAfter('=', "") }
        // An escaped name such as `st%61te` would be a second `state` to the tool that decodes it, yet not to the
        // single-state rule here. No real callback escapes a name, so any `%` in one refuses the whole URL.
        return if (BAD_ESCAPE.containsMatchIn(query) || params.any { '%' in it.first }) null else params
    }

    /** Decodes `%XX` escapes. `+` stays as it is. Null for a malformed escape or a decoded control character. */
    private fun percentDecode(text: String): String? {
        if (BAD_ESCAPE.containsMatchIn(text)) return null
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
        return bytes.toString(Charsets.UTF_8).takeIf { value -> value.none { it.isISOControl() } }
    }

    /** Visible ASCII only: no space, no control character, no backslash, nothing beyond ASCII. */
    private fun isPrintableAscii(text: String): Boolean = text.all { it in '!'..'~' && it != '\\' }

    private const val SCHEME = "http://"
    private const val MAX_PORT = 65_535
    private const val HEX = 16
    private const val ESCAPE_LENGTH = 3
    private val PORT = Regex("[0-9]{1,5}")

    /** A percent-encoded control character (`%00` to `%1f`, `%7f`), which no callback needs. */
    private val ENCODED_CONTROL = Regex("(?i)%(?:[01][0-9a-f]|7f)")

    /** A `%` not followed by two hex digits. */
    private val BAD_ESCAPE = Regex("%(?![0-9a-fA-F]{2})")

    /** The only hosts a callback may name, compared as strings in lower case. */
    val LOOPBACK_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "[::1]")
}
