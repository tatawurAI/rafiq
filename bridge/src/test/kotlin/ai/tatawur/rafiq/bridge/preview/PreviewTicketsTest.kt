package ai.tatawur.rafiq.bridge.preview

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PreviewTicketsTest {
    private var nowMs = 1_000_000L
    private val tickets = PreviewTickets(now = { nowMs })
    private val active: suspend (String) -> Boolean = { true }

    @Test
    fun a_ticket_becomes_a_cookie_for_its_preview_and_device() =
        runBlocking {
            val ticket = tickets.issue("pv_a", "dev_1")
            assertEquals(nowMs + 60_000, ticket.expiresAtMs)
            val cookie = assertNotNull(tickets.redeem(ticket.value, "pv_a", active))
            assertEquals("dev_1", cookie.deviceId)
            assertEquals("dev_1", tickets.deviceFor(cookie.value, "pv_a"))
        }

    @Test
    fun a_ticket_works_once_even_when_twenty_requests_race() =
        runBlocking {
            val ticket = tickets.issue("pv_a", "dev_1")
            val results = (1..20).map { async { tickets.redeem(ticket.value, "pv_a", active) } }.awaitAll()
            assertEquals(1, results.count { it != null })
            assertNull(tickets.redeem(ticket.value, "pv_a", active))
        }

    @Test
    fun an_expired_ticket_is_refused() =
        runBlocking {
            val ticket = tickets.issue("pv_a", "dev_1")
            nowMs += 60_000
            assertNull(tickets.redeem(ticket.value, "pv_a", active))
        }

    @Test
    fun a_ticket_tried_on_another_preview_is_refused_and_spent() =
        runBlocking {
            val ticket = tickets.issue("pv_a", "dev_1")
            assertNull(tickets.redeem(ticket.value, "pv_b", active))
            assertNull(tickets.redeem(ticket.value, "pv_a", active))
        }

    @Test
    fun a_ticket_of_a_device_revoked_since_is_refused() =
        runBlocking {
            val ticket = tickets.issue("pv_a", "dev_1")
            assertNull(tickets.redeem(ticket.value, "pv_a") { it != "dev_1" })
        }

    @Test
    fun a_cookie_works_only_for_its_preview_and_until_it_expires() =
        runBlocking {
            val cookie = assertNotNull(tickets.redeem(tickets.issue("pv_a", "dev_1").value, "pv_a", active))
            assertNull(tickets.deviceFor(cookie.value, "pv_b"))
            assertNull(tickets.deviceFor("not-a-cookie", "pv_a"))
            nowMs += 12 * 3_600_000L
            assertNull(tickets.deviceFor(cookie.value, "pv_a"))
        }

    @Test
    fun an_ended_preview_takes_its_tickets_and_cookies_with_it() =
        runBlocking {
            val cookie = assertNotNull(tickets.redeem(tickets.issue("pv_a", "dev_1").value, "pv_a", active))
            val ticket = tickets.issue("pv_a", "dev_1")
            tickets.forget("pv_a")
            assertNull(tickets.deviceFor(cookie.value, "pv_a"))
            assertNull(tickets.redeem(ticket.value, "pv_a", active))
        }

    @Test
    fun tickets_and_cookies_are_random_and_never_printed() =
        runBlocking {
            val first = tickets.issue("pv_a", "dev_1")
            val second = tickets.issue("pv_a", "dev_1")
            assertNotEquals(first.value, second.value)
            val cookie = assertNotNull(tickets.redeem(first.value, "pv_a", active))
            for (text in listOf(first.toString(), cookie.toString(), tickets.toString())) {
                assertFalse(first.value in text || cookie.value in text, text)
            }
        }
}
