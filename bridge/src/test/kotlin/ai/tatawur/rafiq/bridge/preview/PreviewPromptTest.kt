package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Pacing and the wait to be listed never hide or end a preview your phone just opened. */
@OptIn(ExperimentalCoroutinesApi::class)
class PreviewPromptTest {
    private val noop =
        object : SlotListeners {
            override fun open(preview: Preview) = true

            override fun close(preview: Preview) = Unit
        }

    @Test
    fun opening_a_port_right_after_it_appears_sends_its_preview_id_at_once() =
        runTest {
            val ports = FakeSessionPorts()
            val events = mutableListOf<Pair<Long, EventPayload>>()
            val registry = PreviewRegistry(listOf(PreviewSlot(8443, 18443)), "server.example.ts.net")
            val w =
                PreviewWatcher(
                    ports,
                    registry,
                    PreviewTickets(),
                    noop,
                    { _, p -> events += testScheduler.currentTime to p },
                    log = {},
                )
            w.start(backgroundScope, MutableStateFlow(setOf("ses_a")))
            runCurrent()
            ports.listen("ses_a", 5173)
            // The list goes out and a window opens.
            advanceTimeBy(5.seconds)
            runCurrent()
            val preview = assertIs<PortRequest.Opened>(w.request("ses_a", 5173)).preview
            advanceTimeBy(1.seconds)
            runCurrent()
            val withId =
                events.filter {
                    (it.second as? EventPayload.SessionPortsChanged)?.ports?.any { p ->
                        p.previewId ==
                            preview.id
                    } ==
                        true
                }
            assertEquals(1, withId.size, "the list with the preview id, within a second of the tap")
        }

    @Test
    fun a_preview_whose_port_the_watch_is_slow_to_list_stays_open() =
        runTest {
            val ports = FakeSessionPorts()
            val registry = PreviewRegistry(listOf(PreviewSlot(8443, 18443)), "server.example.ts.net")
            val w = PreviewWatcher(ports, registry, PreviewTickets(), noop, { _, _ -> }, log = {})
            // The session is not watched yet, so nothing lists the port, but a check finds it live.
            w.start(backgroundScope, MutableStateFlow(emptySet()))
            runCurrent()
            ports.listen("ses_a", 5173)
            assertIs<PortRequest.Opened>(w.request("ses_a", 5173))
            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(1, registry.all().size, "port still live, preview ended anyway")
        }
}
