package ai.tatawur.rafiq.bridge

import ai.tatawur.rafiq.bridge.auth.AuthFlows
import ai.tatawur.rafiq.bridge.net.Binding
import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.net.Listener
import ai.tatawur.rafiq.bridge.net.ListenerSnapshot
import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.ProcessEntry
import ai.tatawur.rafiq.bridge.preview.LOOPBACK
import ai.tatawur.rafiq.bridge.preview.OpenResult
import ai.tatawur.rafiq.bridge.preview.PortFolders
import ai.tatawur.rafiq.bridge.preview.PortRequest
import ai.tatawur.rafiq.bridge.preview.Previews
import ai.tatawur.rafiq.bridge.preview.freePort
import ai.tatawur.rafiq.bridge.server.DeviceFixture
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Main's wiring of session ports, sign-ins and previews: the parts must agree on whose port is whose. */
@Timeout(60)
class PortWiringTest {
    private val devices = DeviceFixture()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = CopyOnWriteArrayList<Pair<String, EventPayload>>()
    private val started = mutableListOf<Previews>()

    @AfterEach
    fun close() {
        runBlocking { started.forEach { it.stop() } }
        scope.cancel()
        devices.close()
    }

    private fun config(slots: String) =
        BridgeConfig.fromEnvironment(
            mapOf(
                "RAFIQ_PREVIEW_SLOTS" to slots,
                "RAFIQ_PREVIEW_HOST" to "server.example.ts.net",
            ),
        )

    private fun start(
        config: BridgeConfig,
        ports: FakeSessionPorts = FakeSessionPorts(),
        signIns: AuthFlows = AuthFlows(ports = ports),
        leftovers: List<Pair<String, String>> = emptyList(),
        listedPorts: List<String> = emptyList(),
    ): Previews? =
        runBlocking {
            startPreviews(
                config = config,
                log = PreviewLog({ leftovers }, { listedPorts }) { id, payload -> events += id to payload },
                sessionIds = { listOf("ses_a") },
                roots = { setOf(SESSION_ROOT) },
                ports = ports,
                signIns = signIns,
                deviceActive = { true },
                connections = devices.registry,
                scope = scope,
                audit = LoggingAuditLog { },
                folders = PortFolders.NONE,
            )
        }?.also(started::add)

    private fun previewPorts() = events.mapNotNull { (it.second as? EventPayload.PreviewAvailable)?.port }

    @Test
    fun the_ports_of_every_preview_slot_are_never_a_sessions_own() =
        runBlocking {
            val local = freePort()
            val config = config("8443:$local")
            // The session's process listens on the slot's local and public ports, and on a dev server port.
            val listening = listOf(local, 8443, DEV_PORT).map { Listener(it, CHILD, Binding.LOOPBACK_V4) }
            val ports =
                sessionPortsFor(
                    config = config,
                    roots = { setOf(SESSION_ROOT) },
                    processes = { TABLE },
                    listeners = { ListenerSnapshot.Listed(listening) },
                )

            assertEquals(PortCheck.Reserved, ports.check("ses_a", local))
            assertEquals(PortCheck.Reserved, ports.check("ses_a", 8443))
            assertEquals(PortCheck.Reserved, ports.check("ses_a", config.port))
            assertIs<PortCheck.Eligible>(ports.check("ses_a", DEV_PORT))
            assertEquals(listOf(DEV_PORT), ports.ports("ses_a").map { it.port })
        }

    @Test
    fun the_callback_port_of_an_open_sign_in_is_never_offered_as_a_preview() {
        val ports = FakeSessionPorts()
        val signIns = AuthFlows(ports = ports)
        ports.listen("ses_a", CALLBACK_PORT)
        assertIs<AuthFlows.Opened>(runBlocking { signIns.openRedirect("ses_a", "example.com", SIGN_IN_URL) })
        ports.listen("ses_a", DEV_PORT)

        val previews = assertNotNull(start(config("8443:${freePort()},10000:${freePort()}"), ports, signIns))
        runBlocking {
            assertEquals<PortRequest>(PortRequest.NotEligible, previews.request("ses_a", CALLBACK_PORT))
            assertIs<PortRequest.Opened>(previews.request("ses_a", DEV_PORT))
        }

        assertEquals(listOf(DEV_PORT), previewPorts())
    }

    @Test
    fun an_old_preview_id_answers_ended_after_a_restart() {
        val previews = assertNotNull(start(config("8443:${freePort()}"), leftovers = listOf("ses_a" to "pv_old")))

        assertEquals(listOf("ses_a" to EventPayload.PreviewEnded("pv_old")), events.toList())
        assertEquals(OpenResult.Ended, previews.open("pv_old", "dev_1"))
    }

    @Test
    fun with_no_slot_bound_previews_are_off_and_old_previews_still_end() {
        ServerSocket(0, 1, LOOPBACK).use { taken ->
            assertNull(start(config("8443:${taken.localPort}"), leftovers = listOf("ses_a" to "pv_old")))
        }
        assertEquals(listOf("ses_a" to EventPayload.PreviewEnded("pv_old")), events.toList())
    }

    @Test
    fun a_restart_clears_every_list_of_open_ports_the_log_has_with_previews_on_or_off() {
        start(config("8443:${freePort()}"), listedPorts = listOf("ses_a"))
        assertEquals(listOf("ses_a" to EventPayload.SessionPortsChanged(emptyList())), events.toList())

        events.clear()
        start(BridgeConfig.fromEnvironment(emptyMap()), listedPorts = listOf("ses_b"))
        assertEquals(listOf("ses_b" to EventPayload.SessionPortsChanged(emptyList())), events.toList())
    }

    @Test
    fun without_slots_previews_are_off_and_old_previews_still_end() {
        assertNull(start(BridgeConfig.fromEnvironment(emptyMap()), leftovers = listOf("ses_a" to "pv_old")))
        assertTrue(events.single().second is EventPayload.PreviewEnded)
    }

    private companion object {
        const val SESSION_ROOT = 500L
        const val CHILD = 520L
        const val DEV_PORT = 5173
        const val CALLBACK_PORT = 8085
        const val SIGN_IN_URL =
            "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=st-1" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback"
        val TABLE =
            mapOf(
                1L to ProcessEntry(1, 0, "init"),
                SESSION_ROOT to ProcessEntry(SESSION_ROOT, 1, "agent"),
                CHILD to ProcessEntry(CHILD, SESSION_ROOT, "node"),
            )
    }
}
