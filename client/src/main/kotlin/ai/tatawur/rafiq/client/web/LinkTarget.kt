package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.protocol.api.MAX_AUTH_CALLBACK_URL_CHARS

/**
 * What a link you tapped in a session's content leads to (ADR 0017, part 2). [classifyLink] decides it, and
 * the Terminal and Chat both act on the answer, so a link from a session opens one way only.
 */
sealed interface LinkTarget {
    /** An `https` page on a public host. It opens in your phone's own browser, which relays nothing. */
    data class PublicPage(
        val url: String,
    ) : LinkTarget {
        // A URL can carry a token or a sign-in's state. It is never printed.
        override fun toString(): String = "PublicPage(url=<redacted>)"
    }

    /**
     * A public `https` sign-in page whose one `redirect_uri` is `http` to a loopback host on [callbackPort].
     * Your server opens the sign-in for the session first, then the in-app sign-in browser shows [url] and
     * relays the redirect back (ADR 0017, part 3).
     */
    data class RedirectSignIn(
        val url: String,
        val callbackPort: Int,
    ) : LinkTarget {
        // The URL carries the sign-in's state. It is never printed.
        override fun toString(): String = "RedirectSignIn(url=<redacted>, callbackPort=$callbackPort)"
    }

    /**
     * `http` to `localhost`, `127.0.0.1` or `[::1]` with [port] written out: a port on your server. The app
     * asks your server for a preview of that port for this session, and your server decides if it is one.
     *
     * @property path where the preview opens: the link's path and query, without its fragment (see
     *   [previewPath]). `/` when the link names none.
     */
    data class LoopbackPort(
        val port: Int,
        val path: String = ROOT_PATH,
    ) : LinkTarget {
        // A query can carry a token. The path is never printed.
        override fun toString(): String = "LoopbackPort(port=$port, path=<redacted>)"
    }

    /** Not opened. [reason] says why without the URL. The app offers to copy it instead. */
    data class Refused(
        val reason: LinkRefusal,
    ) : LinkTarget
}

/** Why a link is not opened. */
enum class LinkRefusal {
    /**
     * Not a URL the strict parser can read: spaces, control characters, `%` in the host, no host. A host
     * written outside ASCII is refused too, so a look-alike name cannot pass for the real one.
     */
    MALFORMED,

    /** A scheme other than `http` and `https`: `file:`, `intent:`, `javascript:`, `ssh:` and so on. */
    SCHEME,

    /** User info (`user@host`), which only ever serves to disguise the host. */
    USER_INFO,

    /** Your server's own host, on any port. It holds the API that starts sessions and approves tools. */
    BRIDGE,

    /**
     * A loopback address the app does not ask your server about: `https` to loopback, no port written, or any
     * spelling other than the plain ones (`127.0.0.2`, `2130706433`, `0x7f.1`, `localhost.`, `0.0.0.0.`).
     */
    LOOPBACK,

    /** A host that is not a public name: a LAN or tailnet name, or an IP literal (see [isPrivateNetworkHost]). */
    PRIVATE_NETWORK,

    /** Plain `http` to a host that is not loopback. */
    CLEARTEXT,

    /** Longer than your server accepts for a sign-in URL: over 4096 characters. */
    TOO_LONG,

    /** A sign-in URL with more than one `redirect_uri`, or a loopback redirect with more than one `state`. */
    AMBIGUOUS_SIGN_IN,

    /** A port on your server, but a path your server would not open a preview at (see [previewPath]). */
    PREVIEW_PATH,
}

/**
 * Classifies [raw], a link you tapped in a session, under ADR 0017's rules. Pure, so tests drive every case.
 *
 * Host rules are those of [SignInNavigationPolicy]: the parse is [WebUrl]'s, and loopback and private hosts
 * are recognised in every spelling a browser accepts. A sign-in is recognised as your server's
 * `CallbackUrlPolicy` recognises one: exactly one `redirect_uri`, `http` to a loopback host named as written
 * (`localhost`, `127.0.0.1`, `[::1]`) with an explicit port, and at most one `state`. Your server checks it again.
 *
 * @param bridgeHost the host of your server's origin, or null before pairing. Links to it are refused.
 */
fun classifyLink(
    raw: String,
    bridgeHost: String?,
): LinkTarget {
    val text = raw.trim()
    val url = WebUrl.parse(text)
    val refusal =
        when {
            text.length > MAX_LINK_LENGTH -> LinkRefusal.TOO_LONG
            url == null || hasHiddenCharacters(text) -> LinkRefusal.MALFORMED
            else -> formRefusal(url)
        }
    return if (url == null ||
        refusal != null
    ) {
        refused(refusal ?: LinkRefusal.MALFORMED)
    } else {
        byHost(text, url, bridgeHost)
    }
}

/** The answer for a well-formed `http` or `https` [url], decided by its host. */
private fun byHost(
    text: String,
    url: WebUrl,
    bridgeHost: String?,
): LinkTarget {
    val host = url.host.orEmpty()
    return when {
        // Before the bridge check: only the port goes to your server, so the host names no machine to open.
        url.scheme == HTTP && isLoopbackLiteral(url, PORT_HOSTS) -> {
            val port = url.port
            val path = previewPath(url)
            when {
                port == null -> loopback()
                path == null -> refused(LinkRefusal.PREVIEW_PATH)
                else -> LinkTarget.LoopbackPort(port, path)
            }
        }

        host == bridgeHost?.let(::canonicalHost) -> {
            refused(LinkRefusal.BRIDGE)
        }

        isLoopbackHost(host) -> {
            loopback()
        }

        isPrivateNetworkHost(host) -> {
            refused(LinkRefusal.PRIVATE_NETWORK)
        }

        url.scheme == HTTP -> {
            refused(LinkRefusal.CLEARTEXT)
        }

        else -> {
            publicHttps(text, url)
        }
    }
}

/** What is wrong with the form of [url] whatever its host, or null when nothing is. */
private fun formRefusal(url: WebUrl): LinkRefusal? =
    when {
        url.scheme != HTTP && url.scheme != HTTPS -> LinkRefusal.SCHEME
        url.hasUserInfo -> LinkRefusal.USER_INFO
        url.host == null || url.rawHost?.all { it.code < ASCII_LIMIT } != true -> LinkRefusal.MALFORMED
        else -> null
    }

/** A public `https` page: a redirect sign-in when it declares a loopback callback, else a plain page. */
private fun publicHttps(
    text: String,
    url: WebUrl,
): LinkTarget {
    val redirects = url.queryValues("redirect_uri")
    val states = url.queryValues("state")
    val callback = redirects?.singleOrNull()?.let(::loopbackCallbackPort)
    return when {
        redirects == null || states == null -> refused(LinkRefusal.MALFORMED)
        redirects.size > 1 -> refused(LinkRefusal.AMBIGUOUS_SIGN_IN)
        callback == null -> LinkTarget.PublicPage(handedOn(text, url))
        states.size > 1 -> refused(LinkRefusal.AMBIGUOUS_SIGN_IN)
        else -> LinkTarget.RedirectSignIn(handedOn(text, url), callback)
    }
}

/**
 * [text] as it is handed on: `https`, the canonical host and the written port, then the rest exactly as tapped.
 * Android matches an intent's scheme case-sensitively, so `HTTPS://` would find no browser at all.
 */
private fun handedOn(
    text: String,
    url: WebUrl,
): String {
    val authority = text.indexOf("://") + "://".length
    val rest = text.indexOfAny(charArrayOf('/', '?', '#'), authority).takeIf { it >= 0 } ?: text.length
    return "$HTTPS://${url.host}${url.port?.let { ":$it" }.orEmpty()}${text.substring(rest)}"
}

/**
 * True for a control, format, space or line or paragraph separator character anywhere, or half of a surrogate
 * pair on its own: a right-to-left override, a zero-width space or a no-break space makes the confirmation show
 * something other than the target. A plain space never survives parsing anyway.
 */
private fun hasHiddenCharacters(text: String): Boolean =
    text.codePoints().anyMatch { Character.getType(it).toByte() in HIDDEN_TYPES }

private val HIDDEN_TYPES =
    setOf(
        Character.CONTROL,
        Character.FORMAT,
        Character.SPACE_SEPARATOR,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE,
    )

/** The port of a `redirect_uri` the bridge would relay, or null when it would not. */
private fun loopbackCallbackPort(redirect: String): Int? =
    WebUrl
        .parse(redirect)
        ?.takeIf { it.scheme == HTTP && !it.hasUserInfo && isLoopbackLiteral(it, CALLBACK_HOSTS) }
        ?.port

/** A host in [hosts] as written (any case) with a usable port, or none written. */
private fun isLoopbackLiteral(
    url: WebUrl,
    hosts: Set<String>,
): Boolean = url.rawHost in hosts && url.port.let { it == null || it in 1..MAX_PORT }

private fun loopback() = refused(LinkRefusal.LOOPBACK)

private fun refused(reason: LinkRefusal) = LinkTarget.Refused(reason)

private const val ASCII_LIMIT = 0x80

// Your server's cap on a sign-in URL. A long OAuth URL with a claims parameter still fits.
private const val MAX_LINK_LENGTH = MAX_AUTH_CALLBACK_URL_CHARS
private const val MAX_PORT = 65_535

/**
 * The hosts a tapped link may name for a port on your server: the callback hosts, and `0.0.0.0`, which dev
 * servers print for "every address". Only the port goes to your server, which checks it again. A sign-in's
 * `redirect_uri` may not name `0.0.0.0`: your server's callback rule refuses it.
 */
private val PORT_HOSTS = CALLBACK_HOSTS + "0.0.0.0"
