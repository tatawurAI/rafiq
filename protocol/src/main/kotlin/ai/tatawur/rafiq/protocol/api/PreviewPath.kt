package ai.tatawur.rafiq.protocol.api

/**
 * The one check of the path a preview opens at, the [PreviewOpenRequest.path] of `POST /previews/{id}/open` (ADR
 * 0019). Your server runs it before it issues a ticket, and the app runs it on what you type in the address bar, so
 * both always agree. The preview's proxy sends the path as the `Location` of the `303` that follows the ticket swap,
 * so it must stay on the preview's own origin and never name another one.
 *
 * Accepted only when all of these hold:
 *
 * - it starts with `/`, but not with `//` or `/\`, which a browser reads as another host;
 * - it has no backslash anywhere, which some browsers read as `/`;
 * - every character is printable ASCII other than space: no control characters, no spaces and nothing outside
 *   ASCII, so the `Location` header cannot be split or misread. The app percent-encodes any other character as UTF-8
 *   before it calls this and sends the path, so a link to `/café` still opens. A raw one is refused;
 * - it has no `#` fragment, which the browser keeps to itself anyway;
 * - it has no `.` or `..` segment, also percent-encoded, which a browser would resolve to another path first;
 * - it does not start with the proxy's own [RESERVED_PREFIX];
 * - it is at most [MAX_CHARS] characters.
 *
 * A path that starts with one `/` and is not `/\` holds no scheme and no host, so the redirect can only land on the
 * preview's origin. Never log the path: its query can carry a token.
 */
object PreviewPath {
    /** The longest path accepted, in characters, query included. */
    const val MAX_CHARS = 2048

    /** Where a preview opens when the request names no path. */
    const val ROOT = "/"

    /** The paths the preview's proxy answers itself and never forwards, such as the ticket swap. */
    const val RESERVED_PREFIX = "/__rafiq/"

    /** The path to land on: [ROOT] for null, [path] when it is accepted, and null when it is refused. */
    fun accept(path: String?): String? =
        when {
            path == null -> ROOT
            path.length > MAX_CHARS || !path.startsWith('/') -> null
            path.startsWith("//") || '\\' in path || '#' in path -> null
            path.any { it !in '!'..'~' } -> null
            hasDotSegment(path.substringBefore('?')) -> null
            path.startsWith(RESERVED_PREFIX) -> null
            else -> path
        }

    private fun hasDotSegment(path: String): Boolean =
        path.split('/').any { segment ->
            segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." }
        }
}
