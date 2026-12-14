package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A preview opened for a port that dies before the watch ever lists it still ends, and frees the port number. */
@OptIn(ExperimentalCoroutinesApi::class)
class PreviewUnconfirmedTest {
    private val noopListeners =
        object : SlotListeners {
            override fun open(preview: Preview) = true

            override fun close(preview: Preview) = Unit
        }

    @Test
    fun a_preview_whose_port_dies_before_the_watch_lists_it_ends() =
        runTest {
            val ports = FakeSessionPorts()
            val events = mutableListOf<Pair<String, EventPayload>>()
            val registry = PreviewRegistry(listOf(PreviewSlot(8443, 18443)), "server.example.ts.net")
            val watcher =
                PreviewWatcher(
                    ports,
                    registry,
                    PreviewTickets(),
                    noopListeners,
                    { s, p -> events += s to p },
                    log = {},
                )
            watcher.start(backgroundScope, MutableStateFlow(setOf("ses_a", "ses_b")))
            runCurrent()
            ports.listen("ses_a", 5173)
            assertIs<PortRequest.Opened>(watcher.request("ses_a", 5173))
            ports.stop("ses_a", 5173) // The server dies within a second of the tap.
            advanceTimeBy(120.seconds)
            runCurrent()
            assertTrue(registry.all().isEmpty(), "the port is gone, so its slot is free")
            // A server of another session on the same port number can then be opened.
            ports.listen("ses_b", 5173)
            advanceTimeBy(10.seconds)
            assertIs<PortRequest.Opened>(watcher.request("ses_b", 5173))
        }
}
