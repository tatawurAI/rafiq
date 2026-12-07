package ai.tatawur.rafiq.bridge.net

import kotlin.test.Test
import kotlin.test.assertEquals

/** Each rule of what makes a port a session's, with the input that only that rule refuses. */
class EligibilityTest {
    private val tree = setOf(500L, 520L, 521L)
    private val commands = mapOf(500L to "zsh", 520L to "node", 521L to "esbuild")

    private fun check(
        port: Int,
        vararg listeners: Listener,
        reserved: Set<Int> = setOf(8787, 18443),
    ) = Eligibility.check(port, listeners.toList(), tree, commands, reserved)

    @Test
    fun a_port_of_a_process_in_the_tree_on_loopback_is_eligible_and_names_its_owner() {
        assertEquals(
            PortCheck.Eligible(SessionPort(5173, 520, "node", Loopback.V4)),
            check(5173, Listener(5173, 520, Binding.LOOPBACK_V4)),
        )
    }

    @Test
    fun a_port_below_1024_is_never_a_sessions() {
        assertEquals(PortCheck.Reserved, check(1023, Listener(1023, 520, Binding.LOOPBACK_V4)))
        assertEquals(PortCheck.Eligible::class, check(1024, Listener(1024, 520, Binding.LOOPBACK_V4))::class)
    }

    @Test
    fun rafiqs_own_ports_are_never_a_sessions_even_when_a_session_process_holds_them() {
        assertEquals(PortCheck.Reserved, check(8787, Listener(8787, 520, Binding.LOOPBACK_V4)))
        assertEquals(PortCheck.Reserved, check(18443, Listener(18443, 521, Binding.ANY_V4)))
    }

    @Test
    fun a_port_owned_outside_the_tree_is_refused() {
        // A database or another user's service on loopback.
        assertEquals(PortCheck.NotInSession, check(5432, Listener(5432, 600, Binding.LOOPBACK_V4)))
    }

    @Test
    fun a_port_whose_owner_cannot_be_seen_is_refused() {
        assertEquals(PortCheck.NotInSession, check(5432, Listener(5432, null, Binding.LOOPBACK_V4)))
    }

    @Test
    fun one_foreign_listener_on_the_port_refuses_it_even_beside_one_of_the_session() {
        assertEquals(
            PortCheck.NotInSession,
            check(3000, Listener(3000, 520, Binding.LOOPBACK_V4), Listener(3000, 600, Binding.LOOPBACK_V6)),
        )
    }

    @Test
    fun a_port_bound_only_to_another_address_is_not_listening_as_far_as_the_bridge_is_concerned() {
        assertEquals(PortCheck.NotListening, check(4000, Listener(4000, 520, null)))
        assertEquals(PortCheck.NotListening, check(4000))
    }

    @Test
    fun a_foreign_listener_on_another_address_does_not_matter_since_the_bridge_never_connects_there() {
        assertEquals(
            PortCheck.Eligible(SessionPort(4000, 520, "node", Loopback.V4)),
            check(4000, Listener(4000, 520, Binding.LOOPBACK_V4), Listener(4000, 600, null)),
        )
    }

    @Test
    fun the_address_to_connect_to_is_ipv4_loopback_when_any_ipv4_binding_exists_and_ipv6_loopback_otherwise() {
        assertEquals(Loopback.V4, eligibleAddress(Listener(3000, 520, Binding.ANY_V4)))
        assertEquals(Loopback.V6, eligibleAddress(Listener(3000, 520, Binding.ANY_V6)))
        assertEquals(Loopback.V6, eligibleAddress(Listener(3000, 520, Binding.LOOPBACK_V6)))
        assertEquals(
            Loopback.V4,
            eligibleAddress(Listener(3000, 521, Binding.LOOPBACK_V6), Listener(3000, 520, Binding.LOOPBACK_V4)),
        )
    }

    @Test
    fun a_port_with_several_owners_in_the_tree_names_the_lowest_pid() {
        val result = check(3000, Listener(3000, 521, Binding.ANY_V6), Listener(3000, 520, Binding.ANY_V6))

        assertEquals(520L, (result as PortCheck.Eligible).port.pid)
    }

    @Test
    fun the_ports_of_a_session_are_only_the_eligible_ones_of_its_own_processes() {
        val listeners =
            listOf(
                Listener(5173, 520, Binding.LOOPBACK_V4),
                Listener(3000, 521, Binding.ANY_V6),
                Listener(3000, 600, Binding.ANY_V4),
                Listener(5432, 600, Binding.LOOPBACK_V4),
                Listener(8787, 520, Binding.LOOPBACK_V4),
                Listener(631, 520, Binding.LOOPBACK_V4),
            )

        assertEquals(
            listOf(SessionPort(5173, 520, "node", Loopback.V4)),
            Eligibility.ports(listeners, tree, commands, setOf(8787)),
        )
    }

    private fun eligibleAddress(vararg listeners: Listener) =
        (check(3000, *listeners) as PortCheck.Eligible).port.address
}
