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
                "the hint in the spinner, beside a background shell" to ClaudeScreens.HINT_IN_SPINNER,
            )
        for ((name, screen) in running) assertEquals(ScreenTurn.RUNNING, turnOnScreen(screen), name)
    }

    @Test
    fun the_box_and_footer_with_neither_sign_read_as_no_turn_running_and_count_background_work() {
        val background =
            mapOf(
                "a background shell" to ClaudeScreens.BACKGROUND_SHELL,
                "shells and teammate rows" to ClaudeScreens.BACKGROUND_SHELLS_AND_TEAMMATES,
                "an Esc during background work" to ClaudeScreens.INTERRUPTED_WITH_BACKGROUND_SHELL,
                "background tasks" to ClaudeScreens.BACKGROUND_TASKS,
            )
        for ((name, screen) in background) assertEquals(ScreenTurn.BACKGROUND_WORK, turnOnScreen(screen), name)
        assertEquals(ScreenTurn.IDLE, turnOnScreen(ClaudeScreens.IDLE), "no background work")
        assertEquals(
            ScreenTurn.IDLE,
            turnOnScreen(ClaudeScreens.TEAMMATE_MENTIONS_SHELLS),
            "a teammate row is not a count",
        )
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
    fun a_reply_or_output_line_shaped_like_a_spinner_just_above_the_box_does_not_count() {
        val lookalikes =
            listOf(
                "⏺ Waiting… (5s for the build)",
                "⏺ Waiting… (5s",
                "  ⎿  Retrying… (3s)",
                "  - Polling… (10s)",
                "· Waiting… (5s",
                "· Waiting for the build (5s)",
            )
        for (line in lookalikes) {
            assertEquals(ScreenTurn.IDLE, turnOnScreen(ClaudeScreens.idleBelow(line)), line)
        }
    }

    @Test
    fun a_sign_wrapped_in_a_narrow_pane_still_reads_as_a_turn_running() {
        val wrapped =
            mapOf(
                "the hint" to ClaudeScreens.HINT_WRAPPED,
                "the spinner" to ClaudeScreens.SPINNER_WRAPPED,
                "a long task list under the spinner" to ClaudeScreens.RUNNING_WITH_LONG_TASKS,
            )
        for ((name, screen) in wrapped) assertEquals(ScreenTurn.RUNNING, turnOnScreen(screen), name)
    }

    @Test
    fun text_that_only_looks_like_a_spinner_in_the_reply_does_not_count() {
        // Far above the box, a reply line in the spinner's shape is history, not the spinner.
        val history = "· Waited… (7s)\n" + "⏺ line\n".repeat(8)
        assertEquals(ScreenTurn.IDLE, turnOnScreen(history + ClaudeScreens.IDLE))
    }
}
