package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.tmux.eventually
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.io.BufferedInputStream
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The preview proxy against a real dev server on loopback, through real sockets. ADR 0015 attacks 28 to 36, 41, 44. */
@Timeout(60)
class PreviewProxyTest {
    private val rig = PreviewRig()

    @AfterEach
    fun close() = rig.close()

    private fun send(
        preview: Preview,
        request: String,
    ) = exchange(preview.slot.localPort, request)

    @Test
    fun a_ticket_becomes_an_http_only_host_cookie_and_a_redirect_that_drops_the_ticket() {
        val preview = rig.openPreview()
        val reply =
            send(
                preview,
                browserRequest(
                    rig.ticketPath(preview),
                    cookie = null,
                    headers =
                        listOf("Sec-Fetch-Site" to "none"),
                ),
            )
        assertEquals(303, reply.status)
        assertEquals(listOf("/"), reply.header("Location"))
        val cookie = reply.header("Set-Cookie").single()
        assertTrue(cookie.startsWith("__Host-rafiq_pv_8443="), cookie)
        assertTrue(cookie.endsWith("; Secure; HttpOnly; SameSite=Strict; Path=/"), cookie)
        assertTrue(rig.dev.requests.isEmpty())
    }

    @Test
    fun a_ticket_issued_for_a_path_redirects_there_on_the_previews_own_origin() {
        val preview = rig.openPreview()
        val opened = rig.previews.open(preview.id, rig.deviceId, "/api/health?full=1") as OpenResult.Opened
        val ticketPath = opened.response.url.removePrefix(preview.origin)

        val reply =
            send(preview, browserRequest(ticketPath, cookie = null, headers = listOf("Sec-Fetch-Site" to "none")))

        assertEquals(303, reply.status)
        assertEquals(listOf("/api/health?full=1"), reply.header("Location"))
        assertFalse(rig.logs.any { "/api/health" in it })
    }

    @Test
    fun a_request_with_the_cookie_reaches_the_dev_server_rewritten() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val reply =
            send(
                preview,
                browserRequest(
                    "/app?x=1",
                    cookie = "theme=dark; $cookie",
                    headers =
                        listOf(
                            "Origin" to "https://$PREVIEW_HOST:8443",
                            "Tailscale-User-Login" to "alex@example.com",
                            "Tailscale-Headers-Info" to "x",
                            "Keep-Alive" to "timeout=5",
                        ),
                ),
            )
        assertEquals(200, reply.status)
        assertEquals("hello", reply.body)
        val seen = rig.dev.requests.single()
        assertEquals("/app?x=1", seen.target)
        assertEquals(listOf("localhost:${rig.dev.port}"), seen.all("Host"))
        assertEquals(listOf("http://localhost:${rig.dev.port}"), seen.all("Origin"))
        assertEquals(listOf("theme=dark"), seen.all("Cookie"))
        assertTrue(seen.headers.none { it.name.startsWith("Tailscale-", ignoreCase = true) })
        assertTrue(seen.all("Keep-Alive").isEmpty())
        assertEquals(listOf("close"), seen.all("Connection"))
    }

    @Test
    fun a_ticket_works_once() {
        val preview = rig.openPreview()
        val path = rig.ticketPath(preview)
        val enter = browserRequest(path, headers = listOf("Sec-Fetch-Site" to "none"))
        assertEquals(303, send(preview, enter).status)
        val again = send(preview, enter)
        assertEquals(403, again.status)
        assertTrue(again.header("Set-Cookie").isEmpty())
    }

    @Test
    fun an_expired_ticket_is_refused() {
        val preview = rig.openPreview()
        val path = rig.ticketPath(preview)
        rig.nowMs += 60_000
        assertEquals(403, send(preview, browserRequest(path, headers = listOf("Sec-Fetch-Site" to "none"))).status)
    }

    @Test
    fun a_ticket_for_one_preview_does_not_open_another() {
        val first = rig.openPreview()
        val second =
            FakeDevServer().use { other ->
                rig.openPreview(port = other.port).also {
                    assertEquals(
                        2,
                        rig.previews.registry
                            .all()
                            .size,
                    )
                }
            }
        val path = rig.ticketPath(first)
        val reply =
            send(
                second,
                browserRequest(
                    path,
                    publicPort = second.slot.publicPort,
                    headers =
                        listOf("Sec-Fetch-Site" to "none"),
                ),
            )
        assertEquals(403, reply.status)
        // Spent by the wrong try.
        assertEquals(403, send(first, browserRequest(path, headers = listOf("Sec-Fetch-Site" to "none"))).status)
    }

    @Test
    fun a_ticket_of_a_device_revoked_before_it_was_used_is_refused() {
        val preview = rig.openPreview()
        val path = rig.ticketPath(preview)
        runBlocking { rig.devices.service.revoke(rig.deviceId) }
        assertEquals(403, send(preview, browserRequest(path, headers = listOf("Sec-Fetch-Site" to "none"))).status)
    }

    @Test
    fun without_a_valid_cookie_nothing_reaches_the_dev_server() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val forged = "__Host-rafiq_pv_8443=" + "A".repeat(43)
        for (sent in listOf(null, forged, cookie.replace("8443", "8444"))) {
            assertEquals(403, send(preview, browserRequest("/", cookie = sent)).status, sent)
        }
        rig.nowMs += 12 * 3_600_000L
        assertEquals(403, send(preview, browserRequest("/", cookie = cookie)).status)
        assertTrue(rig.dev.requests.isEmpty())
    }

    @Test
    fun one_previews_cookie_does_not_open_another_preview() {
        FakeDevServer().use { other ->
            val first = rig.openPreview()
            val second = rig.openPreview(port = other.port)
            val cookieA = rig.enter(first)
            val valueA = cookieA.substringAfter('=')
            // The browser sends A's cookie to B's port too, since cookies do not isolate ports.
            for (sent in listOf(cookieA, "__Host-rafiq_pv_${second.slot.publicPort}=$valueA")) {
                val reply = send(second, browserRequest("/", publicPort = second.slot.publicPort, cookie = sent))
                assertEquals(403, reply.status, sent)
            }
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test
    fun a_revoked_devices_cookie_stops_working_at_once() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        assertEquals(200, send(preview, browserRequest("/", cookie = cookie)).status)
        runBlocking { rig.devices.service.revoke(rig.deviceId) }
        assertEquals(403, send(preview, browserRequest("/", cookie = cookie)).status)
        assertEquals(1, rig.dev.requests.size)
    }

    @Test
    fun a_host_other_than_the_previews_own_is_misdirected() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val hosts =
            listOf(
                "attacker.test:8443",
                "localhost:8443",
                "$PREVIEW_HOST:8444",
                PREVIEW_HOST,
                "127.0.0.1:${preview.slot.localPort}",
            )
        for (host in hosts) {
            assertEquals(
                421,
                send(preview, browserRequest("/", cookie = cookie, headers = listOf("Host" to host))).status,
                host,
            )
        }
        assertEquals(421, send(preview, browserRequest("/", cookie = cookie, headers = listOf("Host" to null))).status)
        val twoHosts = browserRequest("/", cookie = cookie).replace("\r\n\r\n", "\r\nHost: attacker.test\r\n\r\n")
        assertEquals(421, send(preview, twoHosts).status)
        assertTrue(rig.dev.requests.isEmpty())
    }

    @Test
    fun a_cross_site_or_unlabelled_request_is_refused_even_with_the_cookie() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        for (site in listOf("cross-site", "same-site", null, "same-origin, cross-site")) {
            assertEquals(
                403,
                send(
                    preview,
                    browserRequest(
                        "/",
                        cookie = cookie,
                        headers =
                            listOf("Sec-Fetch-Site" to site),
                    ),
                ).status,
                site,
            )
        }
        for (origin in listOf(
            "https://attacker.test",
            "https://$PREVIEW_HOST:8444",
            "http://$PREVIEW_HOST:8443",
            "null",
        )) {
            assertEquals(
                403,
                send(preview, browserRequest("/", cookie = cookie, headers = listOf("Origin" to origin))).status,
                origin,
            )
        }
        assertTrue(rig.dev.requests.isEmpty())
    }

    @Test
    fun a_websocket_upgrade_works_with_the_cookie_and_the_previews_origin_only() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val upgrade =
            listOf(
                "Upgrade" to "websocket",
                "Connection" to "Upgrade",
                "Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==",
                "Sec-WebSocket-Version" to "13",
                "Origin" to "https://$PREVIEW_HOST:8443",
            )
        assertEquals(403, send(preview, browserRequest("/ws", cookie = null, headers = upgrade)).status)
        val foreign = upgrade.map { if (it.first == "Origin") it.first to "https://attacker.test" else it }
        assertEquals(403, send(preview, browserRequest("/ws", cookie = cookie, headers = foreign)).status)
        assertTrue(rig.dev.requests.isEmpty())

        Socket(LOOPBACK, preview.slot.localPort).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(browserRequest("/ws", cookie = cookie, headers = upgrade).toByteArray())
            val input = BufferedInputStream(socket.getInputStream())
            val head = HttpMessage.readResponse(input, 64 * 1024)
            assertEquals(101, head.status)
            socket.getOutputStream().write("frame-bytes".toByteArray())
            socket.getOutputStream().flush()
            assertEquals("frame-bytes", String(input.readNBytes("frame-bytes".length)))
        }
        assertEquals(
            listOf("websocket"),
            rig.dev.requests
                .single()
                .all("Upgrade"),
        )
    }

    @Test
    fun only_a_websocket_upgrade_is_forwarded() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val reply =
            send(
                preview,
                browserRequest(
                    "/",
                    cookie = cookie,
                    headers =
                        listOf(
                            "Upgrade" to "h2c",
                            "Connection" to "Upgrade, HTTP2-Settings",
                        ),
                ),
            )
        assertEquals(200, reply.status)
        val seen = rig.dev.requests.single()
        assertTrue(seen.all("Upgrade").isEmpty())
        assertEquals(listOf("close"), seen.all("Connection"))
    }

    @Test
    fun a_redirect_to_the_dev_server_points_at_the_preview_and_others_pass_unchanged() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val local = send(preview, browserRequest("/redirect", cookie = cookie))
        assertEquals(302, local.status)
        assertEquals(listOf("https://$PREVIEW_HOST:8443/login"), local.header("Location"))
        val away = send(preview, browserRequest("/away", cookie = cookie))
        assertEquals(listOf("https://example.test/"), away.header("Location"))
        // The proxy never followed either redirect.
        assertEquals(listOf("/redirect", "/away"), rig.dev.requests.map { it.target })
    }

    @Test
    fun the_dev_server_cannot_set_rafiqs_cookie_or_a_cookie_for_the_whole_tailnet() {
        val preview = rig.openPreview()
        val reply = send(preview, browserRequest("/cookies", cookie = rig.enter(preview)))
        assertEquals(listOf("theme=dark; Path=/"), reply.header("Set-Cookie"))
    }

    @Test
    fun a_port_taken_over_by_another_process_gets_502_and_the_preview_ends() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        rig.ports.listenElsewhere(rig.dev.port)
        assertEquals(502, send(preview, browserRequest("/", cookie = cookie)).status)
        assertTrue(rig.dev.requests.isEmpty())
        // The 502 is written before the preview ends, so the end can land just after the response.
        eventually(
            "the preview ended",
        ) { rig.events.any { (it.second as? EventPayload.PreviewEnded)?.id == preview.id } }
        assertEquals(listOf(preview.id), rig.events.mapNotNull { (it.second as? EventPayload.PreviewEnded)?.id })
        assertEquals(OpenResult.Ended, rig.previews.open(preview.id, rig.deviceId))
    }

    @Test
    fun a_port_that_leaves_ends_the_preview_and_its_slot_answers_503() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        runBlocking { rig.previews.watcher.update("ses_a", emptyList()) }
        val reply = send(preview, browserRequest("/", cookie = cookie))
        assertEquals(503, reply.status)
        assertEquals("", reply.body)
        assertTrue(rig.dev.requests.isEmpty())
        assertEquals(OpenResult.Ended, rig.previews.open(preview.id, rig.deviceId))
    }

    @Test
    fun revoking_a_device_closes_its_open_websocket() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val upgrade =
            listOf("Upgrade" to "websocket", "Connection" to "Upgrade", "Origin" to "https://$PREVIEW_HOST:8443")
        Socket(LOOPBACK, preview.slot.localPort).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(browserRequest("/ws", cookie = cookie, headers = upgrade).toByteArray())
            val input = BufferedInputStream(socket.getInputStream())
            assertEquals(101, HttpMessage.readResponse(input, 64 * 1024).status)
            runBlocking { rig.devices.service.revoke(rig.deviceId) }
            val end = runCatching { input.read() }
            assertFalse(end.exceptionOrNull() is SocketTimeoutException, "the socket stayed open after the revoke")
            assertEquals(-1, end.getOrDefault(-1))
        }
        assertEquals(403, send(preview, browserRequest("/", cookie = cookie)).status)
    }

    @Test
    fun a_second_request_on_the_same_connection_never_reaches_the_dev_server() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val smuggled = "GET /admin HTTP/1.1\r\nHost: localhost\r\n\r\n"
        val body = "abc"
        val first =
            browserRequest("/upload", cookie = cookie, headers = listOf("Content-Length" to body.length.toString())) +
                body +
                smuggled
        assertEquals("abc", send(preview, first).body)
        assertEquals(listOf("/upload"), rig.dev.requests.map { it.target })
    }

    @Test
    fun ambiguous_or_malformed_requests_are_refused_before_the_dev_server() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val both =
            browserRequest(
                "/upload",
                cookie = cookie,
                headers =
                    listOf(
                        "Content-Length" to "3",
                        "Transfer-Encoding" to "chunked",
                    ),
            )
        assertEquals(400, send(preview, both).status)
        val gzip = browserRequest("/upload", cookie = cookie, headers = listOf("Transfer-Encoding" to "gzip, chunked"))
        assertEquals(400, send(preview, gzip).status)
        val bareLf = browserRequest("/", cookie = cookie).replace("\r\nSec-Fetch-Site", "\nSec-Fetch-Site")
        assertEquals(400, send(preview, bareLf).status)
        val huge = browserRequest("/", cookie = cookie, headers = listOf("X-Big" to "a".repeat(17 * 1024)))
        assertEquals(431, send(preview, huge).status)
        assertEquals(404, send(preview, browserRequest("/__rafiq/other", cookie = cookie)).status)
        assertTrue(rig.dev.requests.isEmpty())
    }

    @Test
    fun a_chunked_upload_streams_through() {
        val preview = rig.openPreview()
        val cookie = rig.enter(preview)
        val chunks = "3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n"
        val request =
            browserRequest("/upload", cookie = cookie, headers = listOf("Transfer-Encoding" to "chunked")) + chunks
        assertEquals(chunks, send(preview, request).body)
    }

    @Test
    fun logs_audit_lines_and_events_never_hold_a_ticket_or_a_cookie() {
        val preview = rig.openPreview()
        val spentTicket = rig.ticketPath(preview).substringAfter("ticket=")
        send(
            preview,
            browserRequest("/__rafiq/enter?ticket=$spentTicket", headers = listOf("Sec-Fetch-Site" to "none")),
        )
        send(
            preview,
            browserRequest("/__rafiq/enter?ticket=$spentTicket", headers = listOf("Sec-Fetch-Site" to "none")),
        )
        val unused = rig.ticketPath(preview).substringAfter("ticket=")
        val cookie = rig.enter(preview).substringAfter('=')
        send(preview, browserRequest("/", cookie = "__Host-rafiq_pv_8443=$cookie"))
        send(
            preview,
            browserRequest(
                "/",
                cookie = "__Host-rafiq_pv_8443=$cookie",
                headers =
                    listOf("Sec-Fetch-Site" to "cross-site"),
            ),
        )
        runBlocking { rig.devices.service.revoke(rig.deviceId) }
        send(preview, browserRequest("/", cookie = "__Host-rafiq_pv_8443=$cookie"))
        runBlocking { rig.previews.watcher.update("ses_a", emptyList()) }

        val written = rig.everythingWritten()
        assertContains(written, "outcome=entered")
        for (secret in listOf(spentTicket, unused, cookie, rig.deviceToken)) {
            assertFalse(secret in written, "a secret reached the logs or events")
        }
        assertFalse(rig.previews.toString().contains(cookie))
    }

    private fun enterWith(
        preview: Preview,
        query: String,
    ) = send(preview, browserRequest("/__rafiq/enter$query", headers = listOf("Sec-Fetch-Site" to "none"))).status

    private fun refusalAudits() = rig.logs.filter { "Preview:" in it && "outcome=entered" !in it }

    @Test
    fun a_refused_ticket_is_audited_by_its_reason_and_never_by_its_value() {
        val preview = rig.openPreview()
        val spent = rig.ticketPath(preview).substringAfter("ticket=")
        assertEquals(303, enterWith(preview, "?ticket=$spent"))
        val late = rig.ticketPath(preview).substringAfter("ticket=")

        assertEquals(403, enterWith(preview, "?ticket=$spent"))
        rig.nowMs += 61_000
        assertEquals(403, enterWith(preview, "?ticket=$late"))
        assertEquals(403, enterWith(preview, ""))

        val lines = refusalAudits()
        assertEquals(3, lines.size, lines.toString())
        assertContains(lines[0], "device=unknown")
        assertContains(lines[0], "outcome=ticket_unknown")
        assertContains(lines[1], "device=${rig.deviceId}")
        assertContains(lines[1], "outcome=ticket_expired")
        assertContains(lines[2], "outcome=ticket_missing")
        assertTrue(lines.all { "preview=${preview.id}" in it && "port=${preview.port}" in it })
        assertFalse(rig.everythingWritten().let { spent in it || late in it }, "a ticket reached the logs")
    }

    @Test
    fun refused_tickets_are_audited_at_most_thirty_times_a_minute() {
        val preview = rig.openPreview()
        repeat(PreviewProxy.MAX_REFUSAL_AUDITS + 10) { assertEquals(403, enterWith(preview, "?ticket=made-up-$it")) }
        assertEquals(PreviewProxy.MAX_REFUSAL_AUDITS, refusalAudits().size)

        rig.nowMs += 60_000
        enterWith(preview, "?ticket=made-up")
        assertEquals(PreviewProxy.MAX_REFUSAL_AUDITS + 1, refusalAudits().size)
    }

    @Test
    fun with_a_tailscale_login_set_the_header_must_name_it() {
        PreviewRig(login = "alex@example.com").use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview, "Tailscale-User-Login" to "alex@example.com")
            val request = { login: String? ->
                browserRequest(
                    "/",
                    cookie = cookie,
                    headers =
                        listOf("Tailscale-User-Login" to login),
                )
            }
            assertEquals(403, exchange(preview.slot.localPort, request(null)).status)
            assertEquals(403, exchange(preview.slot.localPort, request("sam@example.com")).status)
            assertEquals(200, exchange(preview.slot.localPort, request("alex@example.com")).status)
        }
    }
}
