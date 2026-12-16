package ai.tatawur.rafiq.bridge.tmux.reader

/**
 * Claude Code panes as `capture-pane -e` returns them, in the shapes Claude Code 2.1 draws, with neutral text. The
 * spinner line sits above the input box, and `esc to interrupt` is in the footer below it.
 */
object ClaudeScreens {
    private const val ESC = "\u001b"
    private val RULE = "─".repeat(40)

    /** A spinner line as drawn, with its colours. The glyph and the verb change from frame to frame. */
    private fun spinner(
        glyph: String = "·",
        verb: String = "Ruminating",
        duration: String = "7s",
    ) = "$ESC[38;5;174m$glyph$ESC[39m $ESC[38;5;180m$verb…$ESC[38;5;174m $ESC[38;5;246m($duration · ↓$ESC[39m " +
        "$ESC[38;5;246m715 tokens · thought for 2s)$ESC[39m"

    private fun footer(text: String) = "$ESC[39m  $ESC[38;5;220m⏵⏵ auto mode$ESC[38;5;246m$text$ESC[39m"

    private const val TEAMMATES = "  ⏺ main\n  ◯ helper  Check the forecast tests\n"

    /** Claude Code's dim suggestion in an empty box. */
    private val SUGGESTION = "❯ $ESC[2mkeep going, ship it$ESC[22m"

    private fun screen(
        above: String,
        box: String,
        below: String,
    ) = "$above\n$RULE weather-app\n$box\n$RULE\n$below"

    /** A turn runs: the spinner above the box, the hint in the footer, teammate rows below it. */
    val RUNNING =
        screen(
            "⏺ Checking the forecast data.\n\n" + spinner(),
            "❯ ",
            footer(" (shift+tab to cycle) · esc to interrupt · ↓ to manage") + "\n" + TEAMMATES,
        )

    /** A long turn with another spinner frame, and a task list between the spinner and the box. */
    val RUNNING_WITH_TASKS =
        screen(
            spinner("✻", "Deploying", "1m 36s") + "\n  ⎿  ◼ Build the image\n     ◻ Run the checks\n",
            "❯ ",
            footer(" (shift+tab to cycle) · esc to interrupt"),
        )

    /** A turn runs while background work does too: the footer counts the tasks and still has the hint. */
    val RUNNING_WITH_BACKGROUND_TASKS =
        screen(
            spinner("✳", "Checking", "42s"),
            "❯ ",
            footer(" on · 2 background tasks · esc to interrupt · ↓ to manage"),
        )

    /** A turn runs with [draft] in the box, as when a turn starts right after a paste. */
    fun runningWithDraft(draft: String) =
        screen(spinner("✢", "Starting", "0s"), "❯ $draft", footer(" (shift+tab to cycle) · esc to interrupt"))

    /** Only the spinner shows a turn: a footer without the hint. */
    val RUNNING_SPINNER_ONLY = screen(spinner("✶", "Pondering", "12s"), "❯ ", "  ? for shortcuts")

    /** Only the footer hint shows a turn: the spinner is between frames. */
    val RUNNING_HINT_ONLY =
        screen("⏺ Checking the forecast data.", "❯ ", footer(" · esc to interrupt · ↓ to manage") + "\n" + TEAMMATES)

    /** The turn ended with `Stop` while a background command runs, so the status is `busy`. */
    val BACKGROUND_SHELL =
        screen(
            "⏺ Version 0.4.0 is on staging. Waiting for the final check before its pull request.\n",
            SUGGESTION,
            footer(" on · 1 shell · ↓ to manage"),
        )

    /** As [BACKGROUND_SHELL], with two shells and teammate rows. */
    val BACKGROUND_SHELLS_AND_TEAMMATES =
        screen("⏺ Both checks are running.\n", "❯ ", footer(" on · 1 shell · ⧉ 2 · ↓ to manage") + "\n" + TEAMMATES)

    /** An Esc at the desk while a background command runs: the turn is over, the work goes on. */
    val INTERRUPTED_WITH_BACKGROUND_SHELL =
        screen(
            "⏺ Bash(./gradlew check)\n  ⎿  Interrupted · What should Claude do instead?\n",
            "❯ ",
            footer(" on · 1 shell · ↓ to manage"),
        )

    /** As [BACKGROUND_SHELL], with the footer that counts background tasks. */
    val BACKGROUND_TASKS = screen("⏺ The checks are running.\n", "❯ ", footer(" on · 2 background tasks · ↓ to manage"))

    /** A spinner with the hint in place of a duration, while the footer counts a background shell. */
    val HINT_IN_SPINNER =
        screen(
            "⏺ Checking the forecast data.\n✻ Thinking… (esc to interrupt)",
            "❯ ",
            footer(" on · 1 shell · ↓ to manage"),
        )

    /** No sign of a turn and no background work, but a teammate row whose task mentions shells. */
    val TEAMMATE_MENTIONS_SHELLS =
        screen(
            "⏺ All done.\n",
            "❯ ",
            footer(" on (shift+tab to cycle)") + "\n  ⏺ main\n  ◯ helper  Close the 2 shells\n",
        )

    /** No sign of a turn, with [line] just above the box and no background work. */
    fun idleBelow(line: String) = screen("⏺ Starting the build.\n$line", "❯ ", footer(" on (shift+tab to cycle)"))

    /** A narrow pane wraps the footer hint onto two lines. */
    val HINT_WRAPPED =
        screen("⏺ Checking the forecast data.", "❯ ", footer(" · esc to") + "\n  interrupt · ↓ to manage")

    /** A narrow pane wraps the spinner's duration onto the next line. */
    val SPINNER_WRAPPED =
        screen("⏺ Checking the forecast data.\n✻ Blanching…\n  (2m 2s · ↓ 226 tokens)", "❯ ", "  ? for shortcuts")

    /** A spinner above a task list too long for a fixed window. */
    val RUNNING_WITH_LONG_TASKS =
        screen(
            spinner("✽", "Building", "3m 4s") + "\n" + (1..12).joinToString("\n") { "     ◻ Step $it" },
            "❯ ",
            "  ? for shortcuts",
        )

    /** No turn and no background work. */
    val IDLE = screen("⏺ All done.\n", SUGGESTION, footer(" on (shift+tab to cycle)"))

    /** Half drawn: the box is there, the footer is not yet. */
    val NO_FOOTER = "⏺ Checking the forecast data.\n$RULE\n❯ \n$RULE\n"

    /** Half drawn: one rule and no box. */
    val ONE_RULE = "⏺ Checking the forecast data.\n$RULE\n❯ \n"

    /** A dialog owns the keys: no prompt mark between the rules. */
    val DIALOG = screen("⏺ Bash(rm -rf build)", " Do you want to proceed?\n ❯ 1. Yes\n   2. No", "  Esc to cancel")
}
