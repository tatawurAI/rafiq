package ai.tatawur.rafiq.bridge.tmux

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StallWatchTest {
    private val watch = StallWatch(QUIET, start = 0)

    @Test
    fun a_reply_still_due_after_a_quiet_spell_gets_a_nudge_and_another_after_the_next_spell() {
        assertFalse(watch.nudgeDue(QUIET - 1, awaitingReply = true), "tmux is not quiet for long enough yet")
        assertTrue(watch.nudgeDue(QUIET, awaitingReply = true))
        assertFalse(watch.nudgeDue(QUIET + 1, awaitingReply = true), "one nudge per quiet spell")
        assertTrue(watch.nudgeDue(2 * QUIET, awaitingReply = true))
    }

    @Test
    fun tmux_going_quiet_after_saying_something_gets_one_nudge_and_the_nudges_own_reply_does_not_make_another() {
        watch.lineRead(10, fromNudge = false)
        assertFalse(watch.nudgeDue(10 + QUIET - 1, awaitingReply = false))
        assertTrue(watch.nudgeDue(10 + QUIET, awaitingReply = false), "a held-back %pause would freeze the view")

        watch.lineRead(20 + QUIET, fromNudge = true)
        assertFalse(watch.nudgeDue(20 + 5 * QUIET, awaitingReply = false), "a quiet view must stay quiet")

        watch.lineRead(30 + 5 * QUIET, fromNudge = false)
        assertTrue(watch.nudgeDue(30 + 6 * QUIET, awaitingReply = false))
    }

    @Test
    fun a_quiet_view_with_nothing_due_is_never_nudged() {
        assertFalse(watch.nudgeDue(100 * QUIET, awaitingReply = false))
    }

    private companion object {
        const val QUIET = 500L
    }
}
