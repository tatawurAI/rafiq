package ai.tatawur.rafiq.bridge.preview

/**
 * The path a preview opens at, from `POST /previews/{id}/open` (ADR 0019). The proxy sends it as the `Location` of
 * the `303` that follows the ticket swap, so it must stay on the preview's own origin and never name another one.
 *
 * Accepted only when all of these hold:
 *
 * - it starts with `/`, but not with `//` or `/\`, which a browser reads as another host;
 * - it has no backslash anywhere, which some browsers read as `/`;
 * - every character is printable ASCII other than space: no control characters, no spaces and nothing outside
 *   ASCII, so the `Location` header cannot be split or misread. Anything else is percent-encoded by the app;
 * - it has no `#` fragment, which the browser keeps to itself anyway;
 * - it has no `.` or `..` segment, also percent-encoded, which a browser would resolve to another path first;
 * - it does not start with the proxy's own [PreviewProxy.RESERVED_PREFIX];
 * - it is at most [MAX_CHARS] characters.
 *
 * A path that starts with one `/` and is not `/\` holds no scheme and no host, so the redirect can only land on the
 * preview's origin. The path itself is never logged: its query can carry a token.
 */
object PreviewPath {
    /** The longest path accepted, in characters, query included. */
    const val MAX_CHARS = 2048

    /** Where a preview opens when the request names no path. */
    const val ROOT = "/"

    /** The path to land on: [ROOT] for null, [path] when it is accepted, and null when it is refused. */
    fun accept(path: String?): String? =
        when {
            path == null -> ROOT
            path.length > MAX_CHARS || !path.startsWith('/') -> null
            path.startsWith("//") || '\\' in path || '#' in path -> null
            path.any { it !in '!'..'~' } -> null
            hasDotSegment(path.substringBefore('?')) -> null
            path.startsWith(PreviewProxy.RESERVED_PREFIX) -> null
            else -> path
        }

    private fun hasDotSegment(path: String): Boolean =
        path.split('/').any { segment ->
            segment.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." }
        }
}
