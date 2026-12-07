package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.server.DeviceFixture
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.io.BufferedInputStream
import java.io.IOException
import java.net.BindException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The attacks of the preview proxy's security review, each now refused. */
@Timeout(60)
class PreviewHardeningTest {
    private fun limits(
        headTimeout: kotlin.time.Duration = 10_000.milliseconds,
        bodyTimeout: kotlin.time.Duration = 60_000.milliseconds,
        maxClients: Int = 64,
    ) = ProxyLimits(
        recheckEvery = 0.milliseconds,
        headTimeout = headTimeout,
        bodyTimeout = bodyTimeout,
        maxClients = maxClients,
    )

    /** Sends one byte every 100 ms, for longer than any deadline here, until the socket breaks. */
    private fun drip(socket: Socket) =
        thread(isDaemon = true) {
            runCatching {
                repeat(DRIP_BYTES) {
                    Thread.sleep(DRIP_EVERY_MS)
                    socket.getOutputStream().write('x'.code)
                    socket.getOutputStream().flush()
                }
            }
        }

    @Test
    fun a_head_sent_a_byte_at_a_time_gets_408_when_its_deadline_passes() {
        PreviewRig(limits = limits(headTimeout = 500.milliseconds)).use { rig ->
            val preview = rig.openPreview()
            Socket(LOOPBACK, preview.slot.localPort).use { socket ->
                // Longer than the drip lasts, so only the proxy's own deadline can produce an answer.
                socket.soTimeout = 15_000
                socket.getOutputStream().write("GET / HTTP/1.1\r\n".toByteArray())
                drip(socket)
                val answer = HttpMessage.readResponse(BufferedInputStream(socket.getInputStream()), 64 * 1024)
                assertEquals(408, answer.status)
            }
            assertTrue(rig.dev.requests.isEmpty())
        }
    }

    @Test
    fun a_body_sent_a_byte_at_a_time_is_cut_when_its_deadline_passes() {
        // A head deadline past the test's own read timeout, so only the body's deadline can end it.
        PreviewRig(limits = limits(headTimeout = 30_000.milliseconds, bodyTimeout = 500.milliseconds)).use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            Socket(LOOPBACK, preview.slot.localPort).use { socket ->
                socket.soTimeout = 15_000
                val head = browserRequest("/upload", cookie = cookie, headers = listOf("Content-Length" to "1000"))
                socket.getOutputStream().write(head.toByteArray())
                drip(socket)
                // The dev server waits for all 1000 bytes, so only the body deadline ends this before 15 s.
                val ended = runCatching { socket.getInputStream().readAllBytes() }
                assertFalse(ended.exceptionOrNull() is SocketTimeoutException, "the slow body held the connection")
            }
        }
    }

    @Test
    fun the_client_cap_is_shared_by_every_slot() {
        PreviewRig(limits = limits(maxClients = 2)).use { rig ->
            val held = mutableListOf<Socket>()
            try {
                val refused =
                    (1..ATTEMPTS).any {
                        // A probe may hold a permit just as a held connection arrives, and the proxy then closes the
                        // held one. Replace those, so both permits end up on slot 8443.
                        held.removeAll { socket -> closedByProxy(socket).also { if (it) socket.close() } }
                        while (held.size < 2) held += Socket(LOOPBACK, rig.slots[0].localPort)
                        Socket(LOOPBACK, rig.slots[1].localPort).use { other ->
                            other.soTimeout = 5_000
                            other.getOutputStream().write(browserRequest("/", 8444).toByteArray())
                            val first = runCatching { other.getInputStream().read() }.getOrDefault(-1)
                            (first == -1).also { if (!it) Thread.sleep(ATTEMPT_PAUSE_MS) }
                        }
                    }
                assertTrue(refused, "slot 8444 still took clients with the cap held on slot 8443")
            } finally {
                held.forEach(Socket::close)
            }
        }
    }

    /** True when the proxy closed [socket]; false while it is still open and waiting for a head. */
    private fun closedByProxy(socket: Socket): Boolean {
        socket.soTimeout = 20
        val read = runCatching { socket.getInputStream().read() }
        return read.exceptionOrNull() !is SocketTimeoutException
    }

    @Test
    fun every_slot_port_stays_bound_and_an_idle_slot_answers_503_with_no_body() {
        PreviewRig().use { rig ->
            rig.slots.forEach { slot ->
                assertFailsWith<BindException> { ServerSocket(slot.localPort, 1, LOOPBACK).close() }
            }
            val idle = exchange(rig.slots[1].localPort, browserRequest("/", 8444))
            assertEquals(503, idle.status)
            assertEquals("", idle.body)
            assertEquals(1, rig.logs.count { "slot 8444" in it })

            val preview = rig.openPreview()
            runBlocking { rig.previews.watcher.update("ses_a", emptyList()) }
            assertFailsWith<BindException> { ServerSocket(preview.slot.localPort, 1, LOOPBACK).close() }
            assertEquals(503, exchange(preview.slot.localPort, browserRequest("/")).status)
            assertTrue(rig.dev.requests.isEmpty())
        }
    }

    @Test
    fun a_slot_port_that_cannot_be_bound_is_skipped_with_one_warning_and_the_other_slot_serves() {
        val devices = DeviceFixture()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ports = FakeSessionPorts()
        val warnings = mutableListOf<String>()
        val free = freePort()
        ServerSocket(0, 1, LOOPBACK).use { taken ->
            val previews =
                Previews(
                    settings =
                        PreviewSettings(
                            listOf(PreviewSlot(8443, taken.localPort), PreviewSlot(8444, free)),
                            PREVIEW_HOST,
                        ),
                    ports = ports,
                    append = { _, _ -> },
                    deviceActive = { true },
                    connections = devices.registry,
                    audit = LoggingAuditLog { },
                    identity = null,
                    scope = scope,
                    warn = warnings::add,
                )
            try {
                assertEquals(listOf(PreviewSlot(8444, free)), previews.slots)
                val warning = warnings.single()
                assertContains(warning, PreviewSettings.SLOTS)
                assertContains(warning, taken.localPort.toString())

                ports.listen("ses_a", 5173)
                runBlocking { previews.watcher.update("ses_a", ports.ports("ses_a")) }
                assertEquals(
                    8444,
                    previews.registry
                        .all()
                        .single()
                        .slot.publicPort,
                )
                assertEquals(403, exchange(free, browserRequest("/", 8444)).status)
            } finally {
                runBlocking { previews.stop() }
            }
        }
        scope.cancel()
        devices.close()
    }

    @Test
    fun a_failed_accept_that_is_not_a_close_is_logged_once_and_the_slot_keeps_serving() {
        val devices = DeviceFixture()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val logs = CopyOnWriteArrayList<String>()
        val failures = AtomicInteger(3)
        val proxy =
            PreviewProxy(
                tickets = PreviewTickets(),
                ports = FakeSessionPorts(),
                deviceActive = { true },
                connections = devices.registry,
                audit = LoggingAuditLog { },
                identity = null,
                onPortLost = {},
                scope = scope,
                host = PREVIEW_HOST,
                log = logs::add,
                acceptClient = { server ->
                    if (failures.getAndDecrement() > 0) throw IOException("Too many open files")
                    server.accept()
                },
            )
        val slot = PreviewSlot(8443, freePort())
        try {
            assertEquals(listOf(slot), proxy.bind(listOf(slot)))

            assertEquals(503, exchange(slot.localPort, browserRequest("/")).status)
            assertEquals(1, logs.count { "could not accept" in it }, logs.toString())
        } finally {
            proxy.closeAll()
            scope.cancel()
            devices.close()
        }
    }

    @Test
    fun a_port_check_that_cannot_tell_gets_502_and_the_preview_stays_open() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            rig.ports.unknown += "ses_a"
            assertEquals(502, exchange(preview.slot.localPort, browserRequest("/", cookie = cookie)).status)
            rig.ports.unknown -= "ses_a"
            assertTrue(rig.events.none { it.second is EventPayload.PreviewEnded })
            assertEquals(200, exchange(preview.slot.localPort, browserRequest("/", cookie = cookie)).status)
        }
    }

    @Test
    fun a_header_name_with_an_underscore_gets_400() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            val request =
                browserRequest(
                    "/upload",
                    cookie = cookie,
                    headers = listOf("Transfer-Encoding" to "chunked", "Transfer_Encoding" to "identity"),
                ) + "5\r\nhello\r\n0\r\n\r\n"
            assertEquals(400, exchange(preview.slot.localPort, request).status)
            assertTrue(rig.dev.requests.isEmpty())
        }
    }

    @Test
    fun a_chunked_body_goes_up_without_chunk_extensions_or_trailers() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            val request =
                browserRequest("/upload", cookie = cookie, headers = listOf("Transfer-Encoding" to "chunked")) +
                    "5 ;ext= x\r\nhello\r\n0\r\nX-Trailer-Cookie: pwn\r\nHost: evil.test\r\n\r\n"
            assertEquals("5\r\nhello\r\n0\r\n\r\n", exchange(preview.slot.localPort, request).body)
        }
    }

    @Test
    fun forwarding_headers_from_the_client_never_reach_the_dev_server() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            val spoofed =
                listOf(
                    "X-Forwarded-For" to "10.0.0.1",
                    "X-Forwarded-Host" to "admin.example.test",
                    "Forwarded" to "for=10.0.0.1",
                )
            assertEquals(
                200,
                exchange(preview.slot.localPort, browserRequest("/", cookie = cookie, headers = spoofed)).status,
            )
            val names =
                rig.dev.requests
                    .last()
                    .headers
                    .map { it.name.lowercase() }
            assertTrue(names.none { it.startsWith("x-forwarded-") || it == "forwarded" }, "forwarded: $names")
        }
    }

    @Test
    fun a_protocol_relative_redirect_to_the_dev_server_points_at_the_preview() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val reply = exchange(preview.slot.localPort, browserRequest("/relative", cookie = rig.enter(preview)))
            assertEquals(listOf("${preview.origin}/login"), reply.header("Location"))
        }
    }

    @Test
    fun ending_a_preview_closes_its_open_websocket() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            val upgrade =
                listOf("Upgrade" to "websocket", "Connection" to "Upgrade", "Origin" to "https://$PREVIEW_HOST:8443")
            Socket(LOOPBACK, preview.slot.localPort).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().write(browserRequest("/ws", cookie = cookie, headers = upgrade).toByteArray())
                val input = BufferedInputStream(socket.getInputStream())
                assertEquals(101, HttpMessage.readResponse(input, 64 * 1024).status)
                runBlocking { rig.previews.watcher.update("ses_a", emptyList()) }
                val end = runCatching { input.read() }
                assertTrue(end.getOrNull() == -1 || end.exceptionOrNull() is IOException)
                assertFalse(end.exceptionOrNull() is SocketTimeoutException, "the WebSocket outlived its preview")
            }
        }
    }

    private companion object {
        const val DRIP_BYTES = 120
        const val DRIP_EVERY_MS = 100L
        const val ATTEMPTS = 100
        const val ATTEMPT_PAUSE_MS = 50L
    }
}
