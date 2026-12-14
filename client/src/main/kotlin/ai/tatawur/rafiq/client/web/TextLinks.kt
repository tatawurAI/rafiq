package ai.tatawur.rafiq.client.web

/**
 * Where `http` and `https` URLs sit in plain [text], such as a tool's output, so the app can make them tappable.
 * A tap still goes through [classifyLink]: this only finds candidates. What usually follows a URL in prose is
 * left out: punctuation that ends a sentence, a closing bracket with no opening one inside the URL, and Markdown
 * emphasis (`*`, `_`, `~`) that does not also appear earlier in the URL. So `(see https://example.com/a).` and
 * `**https://example.com/a**` both give `https://example.com/a`.
 *
 * Linear in the length of [text].
 */
fun findLinks(text: String): List<IntRange> =
    CANDIDATE
        .findAll(text)
        .map { match -> match.range.first until match.range.first + trimmedLength(match.value) }
        .filter { range -> text.substring(range).substringAfter("://").isNotEmpty() }
        .toList()

/** How much of [url] is the link, trimming from the end with running counts so each character is seen twice. */
private fun trimmedLength(url: String): Int {
    val opens = IntArray(BRACKETS.length)
    val closes = IntArray(BRACKETS.length)
    for (char in url) {
        BRACKETS.indexOf(char).takeIf { it >= 0 }?.let { if (it % 2 == 0) opens[it / 2]++ else closes[it / 2]++ }
    }
    // Emphasis is kept only when the same character appears before the run of characters that may be trimmed.
    val tailStart = url.indexOfLast { !isTrimmable(it) } + 1
    val firstEmphasis = EMPHASIS.map { url.indexOf(it) }
    var end = url.length
    while (end > 0) {
        val last = url[end - 1]
        val bracket = BRACKETS.indexOf(last)
        val trim =
            when {
                last in TRAILING -> true
                last in EMPHASIS -> firstEmphasis[EMPHASIS.indexOf(last)] >= tailStart
                bracket >= 0 && bracket % 2 == 1 -> opens[bracket / 2] < closes[bracket / 2]
                else -> false
            }
        if (!trim) break
        if (bracket >= 0) {
            if (bracket % 2 == 0) opens[bracket / 2]-- else closes[bracket / 2]--
        }
        end--
    }
    return end
}

private fun isTrimmable(char: Char): Boolean = char in TRAILING || char in EMPHASIS || char in BRACKETS

// Not after a letter or a digit, so `xhttps://` is not a link but `_https://` and `(https://` are.
private val CANDIDATE = Regex("(?i)(?<![a-z0-9])https?://[^\\s<>\"'`]+")
private const val TRAILING = ".,;:!?"
private const val EMPHASIS = "*_~"

// Pairs: an opening bracket at an even index, its closing one right after.
private const val BRACKETS = "()[]{}"
