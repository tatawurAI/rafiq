package ai.tatawur.rafiq.bridge.tmux.reader

/** What Claude Code's screen says about its turn (ADR 0018). */
internal enum class ScreenTurn {
    /** A spinner line or the interrupt hint shows: a turn runs. */
    RUNNING,

    /** The input box and its footer are drawn, and neither sign of a running turn shows. */
    IDLE,

    /** The screen cannot be read either way, for example while it is half drawn or a dialog owns it. */
    UNCLEAR,
}

/**
 * Reads whether a turn runs from [screen], the pane text the send guard captures, with its colour escapes. The text
 * is matched here and dropped by the caller: it is never logged or stored.
 *
 * Claude Code draws two signs while a turn runs. Above the input box sits a spinner line, such as
 * `· Ruminating… (7s · ↓ 715 tokens)`: a glyph, a word ending in `…`, then ` (` and a duration. Below the box the
 * footer says `esc to interrupt`. The footer may also hold teammate rows, so the whole region below the box is
 * searched. Either sign means [ScreenTurn.RUNNING]. [ScreenTurn.IDLE] needs the box drawn with its prompt mark, a
 * footer below it and neither sign. Anything else is [ScreenTurn.UNCLEAR], so a half-drawn screen never reads as
 * idle. The footer's mode text, such as `1 shell` while a background command runs, is not read.
 */
@Suppress("ReturnCount") // Each sign that the screen is not Claude Code's box answers UNCLEAR right away.
internal fun turnOnScreen(screen: String): ScreenTurn {
    val lines = screen.lines().map(::stripEscapes)
    val rules = lines.indices.filter { lines[it].trimStart().startsWith(RULE) }
    if (rules.size < 2) return ScreenTurn.UNCLEAR
    if (readInputBox(screen) == InputBox.ABSENT) return ScreenTurn.UNCLEAR
    val footer = lines.drop(rules.last() + 1).filter(String::isNotBlank)
    // A task list can sit between the spinner and the box, so a few lines above it are searched.
    val above = lines.take(rules[rules.size - 2]).filter(String::isNotBlank).takeLast(SPINNER_SEARCH_LINES)
    return when {
        footer.any { it.contains(INTERRUPT_HINT, ignoreCase = true) } -> ScreenTurn.RUNNING
        above.any { SPINNER.containsMatchIn(it) } -> ScreenTurn.RUNNING
        footer.isEmpty() -> ScreenTurn.UNCLEAR
        else -> ScreenTurn.IDLE
    }
}

private const val INTERRUPT_HINT = "esc to interrupt"

/** How many lines with text above the box may hold the spinner. */
private const val SPINNER_SEARCH_LINES = 6

/** A glyph, a word ending in `…`, then ` (` and a duration such as `7s` or `1m 36s`. */
private val SPINNER = Regex("^\\s*\\S{1,2}\\s+[^\\s(…][^(…]*…\\s*\\((?:\\d+h\\s*)?(?:\\d+m\\s*)?\\d+s\\b")

/**
 * Whether the agent takes typed input now, given [screen] was captured because its status may allow it (ADR 0018).
 * `idle` does. So does `busy` with no turn open by the hooks when the screen shows no turn running: Claude Code
 * reports `busy` while a background command, monitor or subagent runs after its turn ended with `Stop`, and its
 * input box waits for you then.
 */
internal fun takesInput(
    status: String,
    screen: String,
): Boolean = status == AgentStatus.IDLE || turnOnScreen(screen) == ScreenTurn.IDLE

/** What the input box on [screen] says about typing: empty is ready, anything else is refused. */
internal fun boxReadiness(screen: String?): Readiness =
    when (screen?.let(::readInputBox)) {
        InputBox.EMPTY -> Readiness.Ready
        InputBox.DRAFT -> Readiness.Refused(Refusal.NOT_EMPTY)
        InputBox.ABSENT, null -> Readiness.Refused(Refusal.UNKNOWN)
    }
