package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlin.test.Test
import kotlin.test.assertEquals

/** One card per session: a code from another command takes the card's place, and says so. */
class DeviceCodeWatchTest {
    private val watch = DeviceCodeWatch("ses_1", AuthFlows())
    private val github = DeviceCodeSighting("GitHub", "https://github.com/login/device", "WDJB-MJHT")
    private val microsoft = DeviceCodeSighting("Microsoft", "https://microsoft.com/devicelogin", "F7XK2M9QP")

    @Test
    fun a_code_from_another_command_supersedes_the_open_card() {
        val first = watch.seen("call_1", github).single() as EventPayload.AuthRequired

        val events = watch.seen("call_2", microsoft)

        assertEquals(EventPayload.AuthResolved(first.id, AuthOutcome.SUPERSEDED), events[0])
        assertEquals("F7XK2M9QP", (events[1] as EventPayload.AuthRequired).code)
        assertEquals(2, events.size)
        assertEquals(emptyList(), watch.finished("call_1", AuthOutcome.COMPLETED), "the old command has no card")
    }

    @Test
    fun a_new_code_from_the_same_command_supersedes_its_card_too() {
        val first = watch.seen("call_1", github).single() as EventPayload.AuthRequired

        val events = watch.seen("call_1", github.copy(code = "QRST-UVWX"))

        assertEquals(EventPayload.AuthResolved(first.id, AuthOutcome.SUPERSEDED), events[0])
        assertEquals("QRST-UVWX", (events[1] as EventPayload.AuthRequired).code)
    }

    @Test
    fun the_same_code_seen_again_changes_nothing() {
        watch.seen("call_1", github)

        assertEquals(emptyList(), watch.seen("call_1", github))
        assertEquals(emptyList(), watch.seen("call_2", github))
    }

    @Test
    fun a_card_that_already_closed_is_not_closed_again() {
        val flows = AuthFlows()
        val watch = DeviceCodeWatch("ses_1", flows)
        val card = watch.seen("call_1", github).single() as EventPayload.AuthRequired
        flows.closeSession("ses_1", AuthOutcome.CANCELLED)

        assertEquals(emptyList(), watch.finished("call_1", AuthOutcome.COMPLETED))
        assertEquals(null, flows.close(card.id, AuthOutcome.COMPLETED))
    }
}
