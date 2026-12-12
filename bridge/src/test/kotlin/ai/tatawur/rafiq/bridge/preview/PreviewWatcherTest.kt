package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.net.SessionRoots
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewWatcherTest {
    private val slotA = PreviewSlot(8443, 18443)
    private val slotB = PreviewSlot(10000, 18444)
    private val ports = FakeSessionPorts()
    private val events = mutableListOf<Pair<String, EventPayload>>()
    private val listeners = RecordingListeners()
    private val signInPorts = mutableSetOf<Pair<String, Int>>()
    private val sessions = MutableStateFlow(setOf("ses_a", "ses_b"))

    private fun watcher(slots: List<PreviewSlot> = listOf(slotA, slotB)): PreviewWatcher {
        val registry = PreviewRegistry(slots, "server.example.ts.net")
        return PreviewWatcher(
            ports = ports,
            registry = registry,
            tickets = PreviewTickets(),
            proxies = listeners,
            append = { session, payload -> events += session to payload },
            isSignInPort = { session, port -> (session to port) in signInPorts },
            log = {},
        )
    }

    private fun TestScope.started(slots: List<PreviewSlot> = listOf(slotA, slotB)): PreviewWatcher =
        watcher(slots).also {
            it.start(backgroundScope, sessions)
            runCurrent()
        }

    private fun available() =
        events.mapNotNull { (session, payload) ->
            (payload as? EventPayload.PreviewAvailable)?.let {
                session to
                    it
            }
        }

    private fun ended() = events.mapNotNull { (_, payload) -> (payload as? EventPayload.PreviewEnded)?.id }

    @Test
    fun a_listening_port_becomes_a_preview_on_the_first_free_slot() =
        runTest {
            started()
            ports.listen("ses_a", 5173, command = "node")
            runCurrent()
            val (session, preview) = available().single()
            assertEquals("ses_a", session)
            assertEquals("https://server.example.ts.net:8443/", preview.url)
            assertEquals("node on port 5173", preview.label)
            assertEquals(5173, preview.port)
            assertEquals(listOf(slotA), listeners.opened.map { it.slot })
        }

    @Test
    fun a_port_that_leaves_ends_its_preview_and_frees_the_slot() =
        runTest {
            started(listOf(slotA))
            ports.listen("ses_a", 5173)
            runCurrent()
            ports.stop("ses_a", 5173)
            runCurrent()
            assertEquals(listOf(available().single().second.id), ended())
            assertEquals(listeners.opened, listeners.closed)
            ports.listen("ses_a", 3000)
            runCurrent()
            assertEquals(listOf(5173, 3000), available().map { it.second.port })
        }

    @Test
    fun with_no_slot_free_a_port_waits_without_a_card_and_gets_the_next_free_slot() =
        runTest {
            started(listOf(slotA))
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            assertEquals(listOf(5173), available().map { it.second.port })
            ports.stop("ses_a", 5173)
            runCurrent()
            assertEquals(listOf(5173, 3000), available().map { it.second.port })
            assertEquals("ses_b", available().last().first)
        }

    @Test
    fun a_port_claimed_by_one_session_is_not_offered_by_another() =
        runTest {
            started()
            ports.listen("ses_a", 5173)
            runCurrent()
            ports.listen("ses_b", 5173)
            runCurrent()
            assertEquals(listOf("ses_a"), available().map { it.first })
        }

    @Test
    fun the_callback_port_of_a_sign_in_is_never_a_preview() =
        runTest {
            signInPorts += "ses_a" to 49152
            started()
            ports.listen("ses_a", 49152)
            runCurrent()
            assertTrue(available().isEmpty())
            assertTrue(listeners.opened.isEmpty())
        }

    @Test
    fun the_agents_own_listener_is_never_a_preview_and_holds_no_slot() =
        runTest {
            started(listOf(slotA))
            // Claude Code listens on a localhost port of its own in every session it runs in.
            ports.listen("ses_a", 58130, command = "claude")
            ports.listen("ses_b", 59667, command = "claude")
            runCurrent()
            assertTrue(available().isEmpty())
            assertTrue(listeners.opened.isEmpty())
            // The dev server it starts is a child with its own name, and gets the slot.
            ports.listen("ses_a", 5173, command = "node")
            runCurrent()
            assertEquals(listOf(5173), available().map { it.second.port })
        }

    @Test
    fun a_session_that_ends_ends_its_previews() =
        runTest {
            started()
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            sessions.value = setOf("ses_b")
            runCurrent()
            val endedA = available().single { it.first == "ses_a" }.second.id
            assertEquals(listOf(endedA), ended())
        }

    @Test
    fun a_port_the_proxy_finds_taken_over_ends_its_preview() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val id = available().single().second.id
            watcher.portLost(id)
            assertEquals(listOf(id), ended())
            assertEquals(1, available().size)
        }

    @Test
    fun ports_of_other_processes_and_sessions_that_cannot_be_listed_give_no_preview() =
        runTest {
            ports.listenElsewhere(5432)
            ports.unknown += "ses_b"
            started()
            ports.listen("ses_b", 3000)
            runCurrent()
            assertTrue(available().isEmpty())
        }

    @Test
    fun stopping_the_bridge_ends_every_open_preview() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            watcher.stop()
            assertEquals(available().map { it.second.id }.toSet(), ended().toSet())
            assertEquals(2, listeners.closed.size)
        }

    @Test
    fun a_hostile_process_name_becomes_a_short_printable_label() {
        val bidi = "‮gnp.exe"
        val label = PreviewWatcher.label("evil\u0000\u001b[31m$bidi" + "x".repeat(10_240), 5173)
        assertTrue(label.length <= PreviewWatcher.MAX_LABEL, label)
        assertTrue(label.all { it in ' '..'~' }, label)
        assertTrue(label.endsWith(" on port 5173"), label)
        assertEquals("process on port 80", PreviewWatcher.label("\u0007‏", 80))
    }

    @Test
    fun a_watch_that_ends_for_a_live_session_starts_again_after_ten_seconds() =
        runTest {
            started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val first = available().single().second.id

            ports.endWatch("ses_a")
            runCurrent()
            assertEquals(listOf(first), ended())
            advanceTimeBy(PreviewWatcher.WATCH_RESTART.inWholeMilliseconds - 1)
            assertEquals(1, ports.watchStarts["ses_a"])

            advanceTimeBy(2)
            assertEquals(2, ports.watchStarts["ses_a"])
            assertEquals(listOf(5173, 5173), available().map { it.second.port })
        }

    @Test
    fun a_watch_that_ends_because_ports_cannot_be_listed_here_is_not_started_again() =
        runTest {
            started()
            ports.listable = false
            ports.endWatch("ses_a")
            advanceTimeBy(PreviewWatcher.WATCH_RESTART.inWholeMilliseconds * 10)

            assertEquals(1, ports.watchStarts["ses_a"])
            assertEquals(1, ports.watchStarts["ses_b"])
        }

    @Test
    fun live_sessions_are_those_with_roots_read_from_the_shared_recent_answer() =
        runTest {
            val asked = mutableListOf<String>()
            val roots =
                object : SessionRoots {
                    override suspend fun of(sessionId: String): Set<Long> = error("a poll must not take a fresh look")

                    override suspend fun recent(sessionId: String): Set<Long> {
                        asked += sessionId
                        return if (sessionId == "ses_a") setOf(500L) else emptySet()
                    }
                }

            val live = Previews.liveSessions({ listOf("ses_a", "ses_b") }, roots).first()

            assertEquals(setOf("ses_a"), live)
            assertEquals(listOf("ses_a", "ses_b"), asked)
        }

    /** Records which previews were opened and closed. */
    private class RecordingListeners : SlotListeners {
        val opened = mutableListOf<Preview>()
        val closed = mutableListOf<Preview>()

        override fun open(preview: Preview): Boolean {
            opened += preview
            return true
        }

        override fun close(preview: Preview) {
            closed += preview
        }
    }
}
