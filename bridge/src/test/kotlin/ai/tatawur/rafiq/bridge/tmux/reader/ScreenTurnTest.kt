package ai.tatawur.rafiq.bridge.tmux.reader

import kotlin.test.Test
import kotlin.test.assertEquals

/** What the reader makes of Claude Code's screen while the status says `busy` (ADR 0018). */
class ScreenTurnTest {
    @Test
    fun a_spinner_or_the_interrupt_hint_reads_as_a_turn_running() {
        val running =
            mapOf(
                "spinner and hint" to ClaudeScreens.RUNNING,
                "a task list under the spinner" to ClaudeScreens.RUNNING_WITH_TASKS,
                "spinner only" to ClaudeScreens.RUNNING_SPINNER_ONLY,
                "hint only" to ClaudeScreens.RUNNING_HINT_ONLY,
                "background tasks too" to ClaudeScreens.RUNNING_WITH_BACKGROUND_TASKS,
            )
        for ((name, screen) in running) assertEquals(ScreenTurn.RUNNING, turnOnScreen(screen), name)
    }

    @Test
    fun the_box_and_footer_with_neither_sign_read_as_no_turn_running() {
        val idle =
            mapOf(
                "a background shell" to ClaudeScreens.BACKGROUND_SHELL,
                "shells and teammate rows" to ClaudeScreens.BACKGROUND_SHELLS_AND_TEAMMATES,
                "an Esc during background work" to ClaudeScreens.INTERRUPTED_WITH_BACKGROUND_SHELL,
                "no background work" to ClaudeScreens.IDLE,
            )
        for ((name, screen) in idle) assertEquals(ScreenTurn.IDLE, turnOnScreen(screen), name)
    }

    @Test
    fun a_screen_that_is_half_drawn_or_not_the_box_is_unclear() {
        val unclear =
            mapOf(
                "no footer yet" to ClaudeScreens.NO_FOOTER,
                "one rule" to ClaudeScreens.ONE_RULE,
                "a dialog" to ClaudeScreens.DIALOG,
                "nothing" to "",
            )
        for ((name, screen) in unclear) assertEquals(ScreenTurn.UNCLEAR, turnOnScreen(screen), name)
    }

    @Test
    fun text_that_only_looks_like_a_spinner_in_the_reply_does_not_count() {
        // Far above the box, a reply line in the spinner's shape is history, not the spinner.
        val history = "· Waited… (7s)\n" + "⏺ line\n".repeat(8)
        assertEquals(ScreenTurn.IDLE, turnOnScreen(history + ClaudeScreens.IDLE))
    }
}
