package ai.tatawur.rafiq.bridge.tmux.reader

/** What Claude Code's screen says about its turn (ADR 0018). */
internal enum class ScreenTurn(
    /** True when the screen positively shows no turn running, so typing may go ahead. */
    val noTurn: Boolean,
) {
    /** A spinner line or the interrupt hint shows: a turn runs. */
    RUNNING(noTurn = false),

    /** The input box and its footer are drawn, neither sign of a running turn shows, and nothing else is known. */
    IDLE(noTurn = true),

    /** As [IDLE], and the footer counts background work, such as `1 shell` or `2 background tasks`. */
    BACKGROUND_WORK(noTurn = true),

    /** The screen cannot be read either way, for example while it is half drawn or a dialog owns it. */
    UNCLEAR(noTurn = false),
}

/**
 * Reads whether a turn runs from [screen], the pane text the send guard captures, with its colour escapes. The text
 * is matched here and dropped by the caller: it is never logged or stored.
 *
 * Claude Code draws two signs while a turn runs. Above the input box, below its last `⏺` message, sits a spinner
 * line such as `· Ruminating… (7s · ↓ 715 tokens)`: a spinner glyph, a word ending in `…`, then a duration in
 * brackets. Below the box the footer says `esc to interrupt`. The footer may hold teammate rows too, so the whole
 * region below the box is searched. The hint counts above the box too, for a spinner such as
 * `✻ Thinking… (esc to interrupt)` that shows no duration. Lines are joined before matching, so a sign wrapped in a narrow pane still counts.
 * Either sign means [ScreenTurn.RUNNING].
 *
 * Without either sign, the box must be drawn with its prompt mark and a footer below it. Then a footer whose first
 * line counts background work is [ScreenTurn.BACKGROUND_WORK], and any other is [ScreenTurn.IDLE]. Anything else is
 * [ScreenTurn.UNCLEAR], so a half-drawn screen never reads as idle.
 */
@Suppress("ReturnCount") // Each sign that the screen is not Claude Code's box answers UNCLEAR right away.
internal fun turnOnScreen(screen: String): ScreenTurn {
    val lines = screen.lines().map(::stripEscapes)
    val rules = lines.indices.filter { lines[it].trimStart().startsWith(RULE) }
    if (rules.size < 2) return ScreenTurn.UNCLEAR
    if (readInputBox(screen) == InputBox.ABSENT) return ScreenTurn.UNCLEAR
    val below = lines.drop(rules.last() + 1)
    val footer = joined(below)
    val span = afterLastMessage(lines.take(rules[rules.size - 2]))
    // Teammate rows sit under the footer's first line, the one with the mode and the count of background work.
    val statusLine = below.firstOrNull(String::isNotBlank).orEmpty()
    return when {
        footer.contains(INTERRUPT_HINT, ignoreCase = true) -> ScreenTurn.RUNNING
        joined(span).contains(INTERRUPT_HINT, ignoreCase = true) -> ScreenTurn.RUNNING
        showsSpinner(span) -> ScreenTurn.RUNNING
        footer.isEmpty() -> ScreenTurn.UNCLEAR
        BACKGROUND_MARKER.containsMatchIn(statusLine) -> ScreenTurn.BACKGROUND_WORK
        else -> ScreenTurn.IDLE
    }
}

/**
 * The lines [above] the box after the last `⏺` message or rule, however many, since a task list can sit between the
 * spinner and the box. What came before is history, not the turn's state.
 */
private fun afterLastMessage(above: List<String>): List<String> {
    val anchor = above.indexOfLast { it.trimStart().startsWith(MESSAGE_MARK) || it.trimStart().startsWith(RULE) }
    return above.drop(anchor + 1)
}

/**
 * Whether [span], the lines between the last message and the box, holds a spinner. A reply line starts with `⏺` and a
 * step's output with `⎿`, and neither is a spinner glyph, so a reply that reads like one does not count.
 */
private fun showsSpinner(span: List<String>): Boolean =
    span.indices.any { start ->
        span[start].trimStart().firstOrNull() in SPINNER_GLYPHS && SPINNER.containsMatchIn(joined(span.drop(start)))
    }

/** The lines as one, with each run of whitespace made one space, so a line wrapped in a narrow pane matches whole. */
private fun joined(lines: List<String>): String = lines.joinToString(" ").replace(WHITESPACE, " ").trim()

private val WHITESPACE = Regex("\\s+")

private const val INTERRUPT_HINT = "esc to interrupt"

/** How Claude Code marks its own messages above the box. */
private const val MESSAGE_MARK = "⏺"

/** The glyphs Claude Code's spinner cycles through. Never `⏺` or `⎿`, which start reply and output lines. */
private val SPINNER_GLYPHS = setOf('·', '✢', '✳', '✶', '✻', '✽', '*', '∗', '⋆', '✺', '✹', '✷')

/** A spinner glyph, a word ending in `…`, then ` (`, a duration such as `7s` or `1m 36s`, and the closing `)`. */
private val SPINNER = Regex("^\\S [^\\s(…][^(…]*… ?\\((?:\\d+h ?)?(?:\\d+m ?)?\\d+s\\b[^()]*\\)")

/** How Claude Code's footer counts background work: `1 shell`, `2 shells`, `1 background task` and so on. */
private val BACKGROUND_MARKER = Regex("\\b\\d+ (?:shells?|background tasks?)\\b", RegexOption.IGNORE_CASE)

/**
 * Whether the agent takes typed input now, given [screen] was captured because its status may allow it (ADR 0018).
 * `idle` does. So does `busy` with no turn open by the hooks when the screen shows no turn running: Claude Code
 * reports `busy` while a background command, monitor or subagent runs after its turn ended with `Stop`, and its
 * input box waits for you then.
 */
internal fun takesInput(
    status: String,
    screen: String,
): Boolean = status == AgentStatus.IDLE || turnOnScreen(screen).noTurn

/** What the input box on [screen] says about typing: empty is ready, anything else is refused. */
internal fun boxReadiness(screen: String?): Readiness =
    when (screen?.let(::readInputBox)) {
        InputBox.EMPTY -> Readiness.Ready
        InputBox.DRAFT -> Readiness.Refused(Refusal.NOT_EMPTY)
        InputBox.ABSENT, null -> Readiness.Refused(Refusal.UNKNOWN)
    }
