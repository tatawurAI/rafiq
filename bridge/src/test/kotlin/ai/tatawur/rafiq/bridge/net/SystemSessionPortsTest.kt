package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Polling, the two-poll rule and the "no tool" path, over a process table and a listener list the test controls. */
class SystemSessionPortsTest {
    private val table =
        mapOf(
            1L to ProcessEntry(1, 0, "init"),
            500L to ProcessEntry(500, 1, "agent"),
            520L to ProcessEntry(520, 500, "node"),
            600L to ProcessEntry(600, 1, "postgres"),
        )

    private var listeners = mutableListOf<Listener>()
    private var snapshot: () -> ListenerSnapshot = { ListenerSnapshot.Listed(listeners.toList()) }
    private var toolRuns = 0
    private var psRuns = 0
    private var listingRuns = 0
    private val roots = mutableMapOf("ses_1" to setOf(500L))

    private fun TestScope.ports(reserved: Set<Int> = emptySet()) =
        SystemSessionPorts(
            roots = { roots[it].orEmpty() },
            reserved = { reserved },
            processes = {
                toolRuns++
                psRuns++
                table
            },
            listeners = {
                toolRuns++
                listingRuns++
                snapshot()
            },
            io = StandardTestDispatcher(testScheduler),
            nanos = { testScheduler.currentTime * 1_000_000 },
        )

    @Test
    fun many_watched_sessions_share_one_ps_and_one_listing_per_poll() =
        runTest {
            val sessions = (1..5).map { "ses_$it" }
            sessions.forEach { roots[it] = setOf(500L) }
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            val ports = ports()
            val watching = sessions.map { id -> launch { ports.watch(id).collect {} } }

            testScheduler.runCurrent()
            assertEquals(1 to 1, psRuns to listingRuns)
            testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds)
            testScheduler.runCurrent()
            assertEquals(2 to 2, psRuns to listingRuns)
            watching.forEach { it.cancel() }
        }

    @Test
    fun a_check_always_takes_a_snapshot_of_its_own() =
        runTest {
            val ports = ports()
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            val watching = launch { ports.watch("ses_1").collect {} }
            testScheduler.runCurrent()
            assertEquals(1 to 1, psRuns to listingRuns)

            // The owner changes after the watch's snapshot, within its shared age.
            listeners.clear()
            listeners += Listener(5173, 600, Binding.LOOPBACK_V4)

            assertEquals(PortCheck.NotInSession, ports.check("ses_1", 5173))
            assertEquals(2 to 2, psRuns to listingRuns)
            watching.cancel()
        }

    @Test
    fun a_dev_server_appears_after_two_polls_and_ends_after_two_missed_ones() =
        runTest {
            val ports = ports()
            val seen = mutableListOf<List<Int>>()
            val watching = launch { ports.watch("ses_1").collect { list -> seen += list.map { it.port } } }

            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            testScheduler.advanceTimeBy(1)
            assertEquals(emptyList(), seen, "one poll is not enough")
            testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds)
            assertEquals(listOf(listOf(5173)), seen)

            listeners.clear()
            testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds)
            assertEquals(listOf(listOf(5173)), seen, "one missed poll does not end it")
            testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds)
            assertEquals(listOf(listOf(5173), emptyList()), seen)
            watching.cancel()
        }

    @Test
    fun a_listener_that_lives_for_one_poll_never_appears() =
        runTest {
            val ports = ports()
            val seen = mutableListOf<List<SessionPort>>()
            val watching = launch { ports.watch("ses_1").collect { seen += it } }

            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            testScheduler.advanceTimeBy(1)
            listeners.clear()
            repeat(4) { testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds) }

            assertTrue(seen.all { it.isEmpty() }, "seen: $seen")
            watching.cancel()
        }

    @Test
    fun a_failed_listing_neither_adds_nor_removes_a_port() =
        runTest {
            val ports = ports()
            val seen = mutableListOf<List<Int>>()
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            val watching = launch { ports.watch("ses_1").collect { list -> seen += list.map { it.port } } }
            testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds + 1)
            assertEquals(listOf(listOf(5173)), seen)

            snapshot = { ListenerSnapshot.Failed }
            repeat(3) { testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds) }

            assertEquals(listOf(listOf(5173)), seen)
            watching.cancel()
        }

    @Test
    fun a_machine_with_no_tool_ends_the_watch_and_answers_unknown() =
        runTest {
            snapshot = { ListenerSnapshot.Unavailable("lsof") }
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            val ports = ports()
            assertTrue(ports.listable)

            assertEquals(emptyList(), ports.watch("ses_1").toList())
            assertFalse(ports.listable, "a watch that ended for good is not started again")
            assertEquals(PortCheck.Unknown, ports.check("ses_1", 5173))
            assertEquals(emptyList(), ports.ports("ses_1"))
        }

    @Test
    fun a_session_with_no_live_process_runs_no_tool_and_has_no_ports() =
        runTest {
            roots["ses_1"] = emptySet()
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            val ports = ports()
            val seen = mutableListOf<List<SessionPort>>()
            val watching = launch { ports.watch("ses_1").collect { seen += it } }

            repeat(3) { testScheduler.advanceTimeBy(SessionPorts.POLL_INTERVAL.inWholeMilliseconds) }

            assertEquals(PortCheck.Unknown, ports.check("ses_1", 5173))
            assertEquals(PortCheck.Unknown, ports.check("tmux-not-allowed", 5173))
            assertEquals(0, toolRuns)
            assertTrue(seen.all { it.isEmpty() })
            watching.cancel()
        }

    @Test
    fun a_check_looks_again_and_sees_an_owner_that_changed() =
        runTest {
            val ports = ports()
            listeners += Listener(5173, 520, Binding.LOOPBACK_V4)
            assertEquals(PortCheck.Eligible(SessionPort(5173, 520, "node", Loopback.V4)), ports.check("ses_1", 5173))

            listeners.clear()
            listeners += Listener(5173, 600, Binding.LOOPBACK_V4)

            assertEquals(PortCheck.NotInSession, ports.check("ses_1", 5173))
        }

    @Test
    fun a_reserved_port_is_refused_without_running_a_tool() =
        runTest {
            val ports = ports(reserved = setOf(8787))
            listeners += Listener(8787, 520, Binding.LOOPBACK_V4)

            assertEquals(PortCheck.Reserved, ports.check("ses_1", 8787))
            assertEquals(PortCheck.Reserved, ports.check("ses_1", 80))
            assertEquals(0, toolRuns)
            assertEquals(emptyList(), ports.ports("ses_1"))
        }

    @Test
    fun a_preview_slot_port_joins_the_reserved_ports_and_is_never_offered() =
        runTest {
            var slots = emptySet<Int>()
            listeners += Listener(18443, 520, Binding.LOOPBACK_V4)
            val ports =
                SystemSessionPorts(
                    roots = { roots[it].orEmpty() },
                    reserved = { setOf(8787) },
                    reservedExtra = { slots },
                    processes = { table },
                    listeners = { ListenerSnapshot.Listed(listeners.toList()) },
                    io = StandardTestDispatcher(testScheduler),
                    nanos = { testScheduler.currentTime * 1_000_000 },
                )
            assertEquals(listOf(18443), ports.ports("ses_1").map { it.port })

            slots = setOf(18443)

            assertEquals(PortCheck.Reserved, ports.check("ses_1", 18443))
            assertEquals(PortCheck.Reserved, ports.check("ses_1", 8787))
            assertEquals(emptyList(), ports.ports("ses_1"))
        }
}
