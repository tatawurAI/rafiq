package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.protocol.api.PreviewPath

/** What an address typed into the Previews sheet opens. [parsePreviewAddress] decides it. */
sealed interface PreviewAddress {
    /** A port on your server, to open as a preview at [path] (see [previewPath]). */
    data class Port(
        val port: Int,
        val path: String,
    ) : PreviewAddress {
        // A query can carry a token. The path is never printed.
        override fun toString(): String = "Port(port=$port, path=<redacted>)"
    }

    /**
     * A public `https` page, or a sign-in that returns to `localhost`. It opens as the same link tapped in a
     * session would, through [LinkOpener].
     */
    data class Link(
        val url: String,
    ) : PreviewAddress {
        // A typed URL can carry a token or a sign-in's state, as a tapped one can. It is never printed.
        override fun toString(): String = "Link(url=<redacted>)"
    }

    /** Nothing opens, for [reason]. */
    data class Refused(
        val reason: LinkRefusal,
    ) : PreviewAddress
}

/**
 * Reads [raw], an address typed into the Previews sheet, by the rules of [classifyLink], so a typed address can
 * open no more than the same link tapped in a session.
 *
 * Typing is looser than a link in three ways, and each becomes a link before it is classified:
 *
 * - A bare port, with or without a path: `5174` and `5174/docs` are `http://localhost:5174/docs`.
 * - No scheme in front of a loopback host: `localhost:5174/settings`, `127.0.0.1:5174`, `[::1]:5174` and
 *   `0.0.0.0:5174` are read as `http`.
 * - No scheme in front of any other host: `example.com/docs` is read as `https`, as a browser's address bar does.
 *
 * @param bridgeHost the host of your server's origin, or null before pairing. Addresses on it are refused.
 */
fun parsePreviewAddress(
    raw: String,
    bridgeHost: String?,
): PreviewAddress {
    val text = raw.trim()
    val target =
        when {
            BARE_PORT.matches(text) -> classifyLink("$HTTP://localhost:$text", bridgeHost)
            SCHEME_PREFIX.containsMatchIn(text) -> classifyLink(text, bridgeHost)
            else -> withoutScheme(text, bridgeHost)
        }
    return when (target) {
        is LinkTarget.LoopbackPort -> PreviewAddress.Port(target.port, target.path)
        is LinkTarget.PublicPage -> PreviewAddress.Link(target.url)
        is LinkTarget.RedirectSignIn -> PreviewAddress.Link(target.url)
        is LinkTarget.Refused -> PreviewAddress.Refused(target.reason)
    }
}

/** [text] with no scheme: `http` when that names a port on your server, `https` for anything else. */
private fun withoutScheme(
    text: String,
    bridgeHost: String?,
): LinkTarget {
    val asHttp = classifyLink("$HTTP://$text", bridgeHost)
    val onLoopback =
        asHttp is LinkTarget.LoopbackPort ||
            (asHttp as? LinkTarget.Refused)?.reason in LOOPBACK_ANSWERS
    return if (onLoopback || text.isEmpty()) asHttp else classifyLink("$HTTPS://$text", bridgeHost)
}

/**
 * Where a preview of [url] opens: its path and query as written, without the fragment, or `/` when it names no
 * path. Null when your server would refuse it. Whether a path is allowed is decided by [PreviewPath.accept], the
 * same check your server runs on `POST /previews/{id}/open`, so an address the app accepts is never one the
 * preview refuses. This function only turns the parsed link into that path: [WebUrl] has already dropped the
 * fragment, an empty query is dropped here, and every character outside ASCII is percent-encoded as UTF-8, as a
 * browser would send it, so `/café` opens as `/caf%C3%A9`.
 */
fun previewPath(url: WebUrl): String? {
    val path = url.path.ifEmpty { ROOT_PATH }
    val query = url.query?.takeIf { it.isNotEmpty() }
    return PreviewPath.accept(encodeNonAscii(if (query == null) path else "$path?$query"))
}

private fun encodeNonAscii(text: String): String =
    buildString {
        text.codePoints().forEach { codePoint ->
            if (codePoint < ASCII_END) {
                appendCodePoint(codePoint)
            } else {
                String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).forEach { byte ->
                    append('%').append("%02X".format(byte.toInt() and BYTE_MASK))
                }
            }
        }
    }

private const val ASCII_END = 0x80
private const val BYTE_MASK = 0xff

/** The path a preview opens at when none is asked for. */
const val ROOT_PATH = PreviewPath.ROOT

// Digits, then the end or the start of a path, query or fragment: a port and nothing to say whose.
private val BARE_PORT = Regex("[0-9]+([/?#].*)?")

// A scheme as a link spells it. `localhost:5174` is a host and port, never the scheme "localhost", since what
// follows the colon there is a digit.
private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?![0-9])")

// What `http://` in front of a typed address answers when it is a loopback host, so `https://` would not help.
private val LOOPBACK_ANSWERS = setOf(LinkRefusal.LOOPBACK, LinkRefusal.PREVIEW_PATH)
