package ai.tatawur.rafiq.bridge.auth

/**
 * Splits [text] into lines as a terminal shows them: without ANSI escapes, without the marks Claude Code and boxed
 * output put around a line, and without the lines a unified diff adds or removes.
 */
internal fun terminalLines(text: String): List<String> {
    val lines =
        text
            .replace(OSC, "")
            .replace(CSI, "")
            .replace(OTHER_ESCAPE, "")
            .split('\n')
            .map { raw ->
                // A carriage return redraws the line, so only the text after the last one is on screen.
                raw
                    .removeSuffix("\r")
                    .substringAfterLast('\r')
                    .replace(GUTTER, "")
                    .replace(RIGHT_BORDER, "")
            }
    if (lines.none { DIFF_HUNK.containsMatchIn(it) }) return lines
    return lines.filterNot { line -> DIFF_LINE_STARTS.any { line.startsWith(it) } }
}

private val CSI = Regex("""\u001B\[[0-?]*[ -/]*[@-~]""")
private val OSC = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
private val OTHER_ESCAPE = Regex("""\u001B[@-Z\\-_]""")

// Indentation, the result hook and the step dot at the start of a line, and a box's right edge at its end.
private val GUTTER = Regex("""^[\s⎿│┃⏺●]+""")
private val RIGHT_BORDER = Regex("""[\s│┃]+$""")
private val DIFF_HUNK = Regex("""^@@ -\d+(?:,\d+)? \+\d+(?:,\d+)? @@""")
private val DIFF_LINE_STARTS = listOf("+", "-", "@@", "diff --git", "index ")
