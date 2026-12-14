package ai.tatawur.rafiq.client.web

/**
 * Where `http` and `https` URLs sit in plain [text], such as a tool's output, so the app can make them tappable.
 * A tap still goes through [classifyLink]: this only finds candidates. Punctuation that ends a sentence, and a
 * closing bracket with no opening one inside the URL, are left out, so `(see https://example.com/a).` gives
 * `https://example.com/a`.
 */
fun findLinks(text: String): List<IntRange> =
    CANDIDATE
        .findAll(text)
        .map { match -> match.range.first until match.range.first + trimmedLength(match.value) }
        .filter { range -> text.substring(range).substringAfter("://").isNotEmpty() }
        .toList()

private fun trimmedLength(url: String): Int {
    var end = url.length
    while (end > 0 && shouldTrim(url, end)) end--
    return end
}

private fun shouldTrim(
    url: String,
    end: Int,
): Boolean {
    val last = url[end - 1]
    val open = CLOSERS[last]
    return last in TRAILING || (open != null && url.take(end).count { it == open } < url.take(end).count { it == last })
}

private val CANDIDATE = Regex("(?i)\\bhttps?://[^\\s<>\"'`]+")
private const val TRAILING = ".,;:!?"
private val CLOSERS = mapOf(')' to '(', ']' to '[', '}' to '{')
