package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.protocol.AgentState
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class RecheckTest {
    private fun cards(lastLine: String) =
        CoverView.Cards(
            listOf(
                CoverCard(
                    sessionId = "weather-app",
                    label = "weather-app",
                    status = AgentState.WORKING,
                    lastLine = lastLine,
                    approval = null,
                    moreApprovals = 0,
                    canReply = false,
                    note = null,
                    itemId = 0,
                ),
            ),
            more = 0,
        )

    private val locked = CoverView.Locked(needsYou = true)

    @Test
    fun cards_that_change_are_checked_again_soon() {
        assertEquals(Recheck.Arm(Recheck.SOON_MS), Recheck.after(locked, cards("Reading files"), fromRecheck = false))
        assertEquals(
            Recheck.Arm(Recheck.SOON_MS),
            Recheck.after(cards("Reading files"), cards("Running tests"), fromRecheck = true),
        )
    }

    // Re-arming every 20 s for as long as you look at the same cards wakes the phone about 180 times an hour,
    // and Android then defers the checks that matter once the phone locks.
    @Test
    fun a_check_that_finds_the_same_cards_waits_longer_and_nothing_else_re_arms_it() {
        val same = cards("Reading files")

        assertEquals(Recheck.Arm(Recheck.CALM_MS), Recheck.after(same, same.copy(), fromRecheck = true))
        assertEquals(Recheck.Keep, Recheck.after(same, same.copy(), fromRecheck = false))
    }

    @Test
    fun a_render_without_cards_cancels_the_check() {
        assertEquals(Recheck.Cancel, Recheck.after(cards("Reading files"), locked, fromRecheck = true))
        assertEquals(Recheck.Cancel, Recheck.after(locked, CoverView.Empty, fromRecheck = false))
    }
}
