package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.net.SessionRoots
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    private suspend fun PreviewWatcher.opened(
        session: String,
        port: Int,
    ): Preview = assertIs<PortRequest.Opened>(request(session, port)).preview

    @Test
    fun a_listening_port_takes_no_slot_until_the_phone_asks() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173, command = "node")
            ports.listen("ses_b", 3000, command = "node")
            runCurrent()
            assertTrue(available().isEmpty())
            assertTrue(listeners.opened.isEmpty())

            val preview = watcher.opened("ses_a", 5173)
            val (session, event) = available().single()
            assertEquals("ses_a", session)
            assertEquals(preview.id, event.id)
            assertEquals("https://server.example.ts.net:8443/", event.url)
            assertEquals("node - 5173", event.label)
            assertEquals(5173, event.port)
            assertEquals(listOf(slotA), listeners.opened.map { it.slot })
        }

    @Test
    fun asking_again_for_an_open_port_answers_the_same_preview() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val first = watcher.opened("ses_a", 5173)

            assertEquals(first, watcher.opened("ses_a", 5173))
            assertEquals(1, available().size)
        }

    @Test
    fun the_port_is_checked_again_when_the_phone_asks() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            ports.stop("ses_a", 5173)

            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", 5173))
            assertEquals(listOf("ses_a" to 5173), ports.checks)
        }

    @Test
    fun another_sessions_port_is_not_eligible() =
        runTest {
            // ADR 0017, attack 1: a page or link names a port of another session.
            val watcher = started()
            ports.listen("ses_b", 3000)
            runCurrent()
            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", 3000))

            // The same holds once the other session has a preview of it.
            watcher.opened("ses_b", 3000)
            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", 3000))
            assertEquals(listOf("ses_b"), available().map { it.first })
        }

    @Test
    fun rafiqs_own_ports_and_other_processes_ports_are_not_eligible() =
        runTest {
            // ADR 0017, attack 2: the bridge port and a slot's local port.
            ports.reserved = setOf(8740, slotA.localPort)
            ports.listenElsewhere(5432)
            val watcher = started()
            for (port in listOf(8740, slotA.localPort, 5432, 80)) {
                assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", port), "port $port")
            }
            assertTrue(listeners.opened.isEmpty())
        }

    @Test
    fun with_every_slot_taken_the_answer_lists_them_and_nothing_closes() =
        runTest {
            val watcher = started(listOf(slotA))
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            val held = watcher.opened("ses_a", 5173)

            val busy = assertIs<PortRequest.SlotsBusy>(watcher.request("ses_b", 3000))
            assertEquals(listOf(held), busy.previews)
            assertTrue(listeners.closed.isEmpty())
            assertTrue(ended().isEmpty())

            // Once you close one, the next ask gets its slot.
            assertTrue(watcher.close(held.id))
            assertEquals(3000, watcher.opened("ses_b", 3000).port)
        }

    @Test
    fun closing_ends_a_preview_and_frees_its_slot_once() =
        runTest {
            val watcher = started(listOf(slotA))
            ports.listen("ses_a", 5173)
            runCurrent()
            val preview = watcher.opened("ses_a", 5173)

            assertTrue(watcher.close(preview.id))
            assertFalse(watcher.close(preview.id))
            assertFalse(watcher.close("pv_unknown"))
            assertEquals(listOf(preview.id), ended())
            assertEquals(listOf(preview), listeners.closed)
        }

    @Test
    fun a_port_that_leaves_ends_its_preview_and_frees_the_slot() =
        runTest {
            val watcher = started(listOf(slotA))
            ports.listen("ses_a", 5173)
            runCurrent()
            watcher.opened("ses_a", 5173)
            ports.stop("ses_a", 5173)
            runCurrent()
            assertEquals(listOf(available().single().second.id), ended())
            assertEquals(listeners.opened, listeners.closed)
            ports.listen("ses_a", 3000)
            runCurrent()
            assertEquals(3000, watcher.opened("ses_a", 3000).port)
        }

    @Test
    fun a_preview_asked_for_before_the_watch_lists_its_port_stays_until_the_port_leaves() =
        runTest {
            val watcher = watcher()
            // The watch has listed nothing for the session yet, but the port is the session's when the phone asks.
            ports.listen("ses_a", 5173)
            val preview = watcher.opened("ses_a", 5173)
            watcher.update("ses_a", emptyList())
            assertTrue(ended().isEmpty(), "a list from before the port was seen does not end it")

            watcher.update("ses_a", ports.ports("ses_a"))
            watcher.update("ses_a", emptyList())
            assertEquals(listOf(preview.id), ended())
        }

    @Test
    fun the_callback_port_of_a_sign_in_is_never_a_preview() =
        runTest {
            signInPorts += "ses_a" to 49152
            val watcher = started()
            ports.listen("ses_a", 49152)
            runCurrent()
            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", 49152))
            assertTrue(listeners.opened.isEmpty())
        }

    @Test
    fun a_preview_whose_port_becomes_a_sign_ins_callback_ends() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 49152)
            runCurrent()
            val preview = watcher.opened("ses_a", 49152)
            signInPorts += "ses_a" to 49152
            watcher.update("ses_a", ports.ports("ses_a"))
            assertEquals(listOf(preview.id), ended())
        }

    @Test
    fun the_agents_own_listener_is_never_a_preview() =
        runTest {
            val watcher = started(listOf(slotA))
            // Claude Code listens on a localhost port of its own in every session it runs in.
            ports.listen("ses_a", 58130, command = "claude")
            runCurrent()
            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_a", 58130))
            assertTrue(listeners.opened.isEmpty())
            // The dev server it starts is a child with its own name, and can have the slot.
            ports.listen("ses_a", 5173, command = "node")
            runCurrent()
            assertEquals(5173, watcher.opened("ses_a", 5173).port)
        }

    @Test
    fun a_session_that_ends_ends_its_previews() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            val endedA = watcher.opened("ses_a", 5173).id
            watcher.opened("ses_b", 3000)
            sessions.value = setOf("ses_b")
            runCurrent()
            assertEquals(listOf(endedA), ended())
        }

    @Test
    fun a_port_the_proxy_finds_taken_over_ends_its_preview() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val id = watcher.opened("ses_a", 5173).id
            watcher.portLost(id)
            assertEquals(listOf(id), ended())
            assertEquals(1, available().size)
        }

    @Test
    fun a_session_whose_ports_cannot_be_listed_gives_no_preview() =
        runTest {
            ports.unknown += "ses_b"
            val watcher = started()
            ports.listen("ses_b", 3000)
            runCurrent()
            assertEquals<PortRequest>(PortRequest.NotEligible, watcher.request("ses_b", 3000))
        }

    @Test
    fun stopping_the_bridge_ends_every_open_preview() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            ports.listen("ses_b", 3000)
            runCurrent()
            watcher.opened("ses_a", 5173)
            watcher.opened("ses_b", 3000)
            watcher.stop()
            assertEquals(available().map { it.second.id }.toSet(), ended().toSet())
            assertEquals(2, listeners.closed.size)
        }

    private fun portLists(session: String = "ses_a") =
        events.filter { it.first == session }.mapNotNull { (it.second as? EventPayload.SessionPortsChanged)?.ports }

    private fun TestScope.afterWindow() {
        advanceTimeBy(PreviewWatcher.PUBLISH_EVERY.inWholeMilliseconds + 1)
        runCurrent()
    }

    @Test
    fun the_ports_a_session_may_open_are_sent_when_they_change() =
        runTest {
            ports.reserved = setOf(8740)
            started()
            ports.listen("ses_a", 5173, command = "node")
            runCurrent()
            assertEquals(listOf(listOf(OpenPort(5173, "node - 5173"))), portLists())

            // The agent's own listener and Rafiq's own ports are never in the list, so nothing changes.
            ports.listen("ses_a", 58130, command = "claude")
            ports.listen("ses_a", 8740)
            runCurrent()
            assertEquals(1, portLists().size)

            ports.listen("ses_a", 8000, command = "python3")
            afterWindow()
            ports.stop("ses_a", 5173)
            afterWindow()
            assertEquals(
                listOf(
                    listOf(OpenPort(5173, "node - 5173")),
                    listOf(OpenPort(5173, "node - 5173"), OpenPort(8000, "python3 - 8000")),
                    listOf(OpenPort(8000, "python3 - 8000")),
                ),
                portLists(),
            )
            assertTrue(portLists("ses_b").isEmpty(), "a session that never listened sends nothing")
        }

    @Test
    fun a_listener_that_comes_and_goes_sends_at_most_one_list_per_window_and_the_last_one_wins() =
        runTest {
            started()
            // A port that flaps every poll for a minute: 30 changes.
            repeat(30) { n ->
                if (n % 2 == 0) ports.listen("ses_a", 5173) else ports.stop("ses_a", 5173)
                advanceTimeBy(2_000)
                runCurrent()
            }
            ports.listen("ses_a", 8000, command = "python3")
            afterWindow()

            val windows = (60_000 / PreviewWatcher.PUBLISH_EVERY.inWholeMilliseconds).toInt() + 2
            assertTrue(portLists().size <= windows, "${portLists().size} lists for 30 changes")
            assertEquals(listOf(OpenPort(8000, "python3 - 8000")), portLists().last())
        }

    @Test
    fun a_sign_ins_callback_port_is_not_in_the_list() =
        runTest {
            signInPorts += "ses_a" to 49152
            started()
            ports.listen("ses_a", 49152)
            ports.listen("ses_a", 5173)
            runCurrent()
            assertEquals(listOf(5173), portLists().last().map { it.port })
        }

    @Test
    fun the_list_names_the_preview_open_on_a_port_while_it_is_open() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val preview = watcher.opened("ses_a", 5173)
            afterWindow()
            assertEquals(listOf(OpenPort(5173, "node - 5173", preview.id)), portLists().last())
            // The preview event comes first, so the app knows the id the list names.
            val kinds = events.map { it.second::class.simpleName }
            assertTrue(kinds.indexOf("PreviewAvailable") < kinds.lastIndexOf("SessionPortsChanged"), kinds.toString())

            watcher.close(preview.id)
            afterWindow()
            assertEquals(listOf(OpenPort(5173, "node - 5173")), portLists().last())
            assertEquals(3, portLists().size)
        }

    @Test
    fun a_session_that_ends_sends_an_empty_list() =
        runTest {
            started()
            ports.listen("ses_a", 5173)
            runCurrent()
            sessions.value = setOf("ses_b")
            afterWindow()
            assertEquals(emptyList(), portLists().last())
        }

    @Test
    fun stopping_the_bridge_sends_no_list() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            watcher.opened("ses_a", 5173)
            val before = portLists().size
            watcher.stop()
            assertEquals(before, portLists().size)
        }

    @Test
    fun a_hostile_process_name_becomes_a_short_printable_label() {
        val bidi = "‮gnp.exe"
        val label = PreviewWatcher.label("evil\u0000\u001b[31m$bidi" + "x".repeat(10_240), null, 5173)
        assertTrue(label.length <= PreviewWatcher.MAX_LABEL, label)
        assertTrue(label.all { it in ' '..'~' }, label)
        assertTrue(label.endsWith(" - 5173"), label)
        assertEquals("process - 80", PreviewWatcher.label("\u0007‏", null, 80))
    }

    @Test
    fun a_label_names_the_folder_so_two_servers_of_one_command_differ() {
        assertEquals("node - weather-app - 5173", PreviewWatcher.label("node", "weather-app", 5173))
        assertEquals("node - docs-site - 3000", PreviewWatcher.label("node", "docs-site", 3000))
        assertEquals("python3 - 8000", PreviewWatcher.label("python3", null, 8000))
        // A folder that cleans to nothing is left out, not shown empty.
        assertEquals("python3 - 8000", PreviewWatcher.label("python3", "\u202e\u0007", 8000))
    }

    @Test
    fun a_long_or_hostile_folder_is_cut_and_marked_and_the_port_stays_whole() {
        val label = PreviewWatcher.label("x".repeat(200), "\u001b[31m‮" + "f".repeat(10_240), 65535)

        assertTrue(label.length <= PreviewWatcher.MAX_LABEL, label)
        assertTrue(label.all { it in ' '..'~' }, label)
        assertTrue(label.endsWith(".. - 65535"), label)
        assertTrue(label.startsWith("x".repeat(PreviewWatcher.MAX_COMMAND_WITH_FOLDER) + " - [31m"), label)
    }

    @Test
    fun the_folder_is_looked_up_once_per_new_port_and_named_in_the_list_and_the_preview() =
        runTest {
            val asked = mutableListOf<Set<Long>>()
            val folders =
                PortFolders(
                    { pids ->
                        asked += pids
                        pids.associateWith { "/srv/projects/weather-app" }
                    },
                    home = "/home/someone",
                    io = Dispatchers.Unconfined,
                )
            val watcher =
                PreviewWatcher(
                    ports,
                    PreviewRegistry(listOf(slotA), "server.example.ts.net"),
                    PreviewTickets(),
                    listeners,
                    { session, payload -> events += session to payload },
                    log = {},
                    folders = folders,
                )
            watcher.start(backgroundScope, sessions)
            ports.listen("ses_a", 5173, pid = 4242)
            runCurrent()
            ports.listen("ses_a", 8000, pid = 4343, command = "python3")
            runCurrent()
            watcher.opened("ses_a", 5173)

            assertEquals(listOf(setOf(4242L), setOf(4343L)), asked)
            assertEquals("node - weather-app - 5173", available().single().second.label)
            assertEquals(
                listOf(OpenPort(5173, "node - weather-app - 5173", available().single().second.id)),
                portLists().last().filter { it.port == 5173 },
            )
        }

    @Test
    fun a_watch_that_ends_for_a_live_session_starts_again_after_ten_seconds() =
        runTest {
            val watcher = started()
            ports.listen("ses_a", 5173)
            runCurrent()
            val first = watcher.opened("ses_a", 5173).id

            ports.endWatch("ses_a")
            runCurrent()
            assertEquals(listOf(first), ended())
            advanceTimeBy(PreviewWatcher.WATCH_RESTART.inWholeMilliseconds - 1)
            assertEquals(1, ports.watchStarts["ses_a"])

            advanceTimeBy(2)
            assertEquals(2, ports.watchStarts["ses_a"])
            assertEquals(5173, watcher.opened("ses_a", 5173).port)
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
