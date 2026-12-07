package ai.tatawur.rafiq.bridge.net

import kotlin.test.Test
import kotlin.test.assertEquals

class PortDebounceTest {
    private val vite = SessionPort(5173, 520, "node", Loopback.V4)
    private val api = SessionPort(3000, 521, "node", Loopback.V4)

    @Test
    fun a_port_counts_once_it_was_seen_in_two_polls_in_a_row() {
        val debounce = PortDebounce()

        assertEquals(emptyList(), debounce.update(listOf(vite)))
        assertEquals(listOf(vite), debounce.update(listOf(vite)))
    }

    @Test
    fun a_port_seen_in_one_poll_only_never_counts() {
        val debounce = PortDebounce()

        debounce.update(listOf(vite))
        debounce.update(emptyList())

        assertEquals(emptyList(), debounce.update(listOf(vite)))
    }

    @Test
    fun a_port_that_counts_survives_one_missed_poll_and_goes_after_two() {
        val debounce = PortDebounce()
        debounce.update(listOf(vite, api))
        debounce.update(listOf(vite, api))

        assertEquals(listOf(api, vite), debounce.update(listOf(api)))
        assertEquals(listOf(api), debounce.update(listOf(api)))
    }

    @Test
    fun a_missed_poll_followed_by_a_sighting_starts_the_count_of_misses_again() {
        val debounce = PortDebounce()
        debounce.update(listOf(vite))
        debounce.update(listOf(vite))

        debounce.update(emptyList())
        debounce.update(listOf(vite))

        assertEquals(listOf(vite), debounce.update(emptyList()))
    }

    @Test
    fun a_port_that_counts_follows_its_latest_owner() {
        val debounce = PortDebounce()
        debounce.update(listOf(vite))
        debounce.update(listOf(vite))
        val restarted = vite.copy(pid = 530)

        assertEquals(listOf(restarted), debounce.update(listOf(restarted)))
    }
}
