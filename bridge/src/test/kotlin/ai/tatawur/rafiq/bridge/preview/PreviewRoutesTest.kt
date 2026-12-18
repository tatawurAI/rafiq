package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_SESSION
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.server.BridgeSecurity
import ai.tatawur.rafiq.bridge.server.DevicePrincipalKey
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.server.PerDeviceRateLimit
import ai.tatawur.rafiq.bridge.server.installErrorShape
import ai.tatawur.rafiq.bridge.server.installSecurity
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.SlotsBusyError
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(60)
class PreviewRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val rig = PreviewRig()
    private val audit = CopyOnWriteArrayList<String>()

    @AfterEach
    fun close() = rig.close()

    private fun ApplicationTestBuilder.module() {
        application {
            install(ContentNegotiation) { json(protocolJson) }
            installErrorShape()
            installSecurity(BridgeSecurity("127.0.0.1", emptyList(), rig.devices.service))
            routing {
                previewRoutes(
                    rig.previews,
                    PerDeviceRateLimit(now = { rig.nowMs }),
                    PerDeviceRateLimit(now = { rig.nowMs }),
                    PerDeviceRateLimit(now = { rig.nowMs }),
                    LoggingAuditLog(audit::add),
                ) {
                    it.attributes[DevicePrincipalKey].deviceId
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.open(
        id: String,
        token: String? = rig.deviceToken,
        body: String? = null,
    ): HttpResponse =
        client.post("/previews/$id/open") {
            header(HttpHeaders.Host, "127.0.0.1")
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            body?.let {
                contentType(ContentType.Application.Json)
                setBody(it)
            }
        }

    /** The path the ticket in an open answer lands on, found by spending the ticket. */
    private suspend fun HttpResponse.landing(preview: Preview): String {
        val url = protocolJson.decodeFromString(PreviewOpenResponse.serializer(), bodyAsText()).url
        val swapped = rig.previews.tickets.swap(url.substringAfter("ticket="), preview.id) { true }
        return (swapped as Redemption.Granted).path
    }

    private suspend fun ApplicationTestBuilder.openPort(
        port: Int,
        session: String = "ses_a",
    ): HttpResponse =
        client.post("/sessions/$session/ports/$port/preview") {
            header(HttpHeaders.Host, "127.0.0.1")
            header(HttpHeaders.Authorization, "Bearer ${rig.deviceToken}")
        }

    private suspend fun ApplicationTestBuilder.closePreview(id: String): HttpResponse =
        client.post("/previews/$id/close") {
            header(HttpHeaders.Host, "127.0.0.1")
            header(HttpHeaders.Authorization, "Bearer ${rig.deviceToken}")
        }

    private fun available() = rig.events.mapNotNull { it.second as? EventPayload.PreviewAvailable }

    private suspend fun HttpResponse.code() =
        protocolJson.decodeFromString(ApiError.serializer(), bodyAsText()).error.code

    @Test
    fun opening_a_preview_returns_a_ticket_url_on_its_own_origin() =
        testApplication {
            module()
            val preview = rig.openPreview()
            val response = open(preview.id)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val body = protocolJson.decodeFromString(PreviewOpenResponse.serializer(), response.bodyAsText())
            assertTrue(body.url.startsWith("https://$PREVIEW_HOST:8443/__rafiq/enter?ticket="), "unexpected origin")
            assertEquals(rig.nowMs + 60_000, body.expiresAtMs)
            val ticket = body.url.substringAfter("ticket=")
            assertTrue(audit.single().contains("outcome=opened"))
            assertFalse(audit.any { ticket in it } || rig.logs.any { ticket in it })
        }

    @Test
    fun an_open_with_a_path_lands_there_and_one_without_lands_on_the_root() =
        testApplication {
            module()
            val preview = rig.openPreview()

            val withPath = open(preview.id, body = """{"path":"/api/health?full=1"}""")
            assertEquals(HttpStatusCode.OK, withPath.status)
            assertEquals("/api/health?full=1", withPath.landing(preview))
            // What the app sent before paths existed, and what a client with no body sends.
            assertEquals("/", open(preview.id, body = "{}").landing(preview))
            assertEquals("/", open(preview.id, body = """{"path":null}""").landing(preview))
            assertEquals("/", open(preview.id).landing(preview))
            assertFalse((audit + rig.logs).any { "/api/health" in it })
        }

    @Test
    fun a_path_off_the_previews_origin_is_refused_without_a_ticket_or_an_echo() =
        testApplication {
            module()
            val preview = rig.openPreview()
            for (path in listOf("//example.test/", "https://example.test/", "/__rafiq/enter", "/a#b")) {
                val response = open(preview.id, body = """{"path":"$path"}""")
                assertEquals(HttpStatusCode.BadRequest, response.status, path)
                assertEquals("invalid_preview_path", response.code())
                assertFalse("example.test" in response.bodyAsText())
            }
            val notJson = open(preview.id, body = "path=/x")
            assertEquals(HttpStatusCode.BadRequest, notJson.status)
            assertEquals("invalid_preview_path", notJson.code())
            assertTrue(audit.all { "outcome=invalid_preview_path" in it }, audit.toString())
            assertFalse((audit + rig.logs).any { "example.test" in it })
        }

    @Test
    fun an_open_body_past_its_limit_is_refused() =
        testApplication {
            module()
            val preview = rig.openPreview()
            val path = "/" + "a".repeat(MAX_OPEN_BODY_BYTES)

            val response = open(preview.id, body = """{"path":"$path"}""")

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertTrue(audit.single().contains("outcome=payload_too_large"), audit.toString())
        }

    @Test
    fun an_unknown_or_ended_preview_says_which() =
        testApplication {
            module()
            val unknown = open("pv_nothing")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertEquals("unknown_preview", unknown.code())
            val preview = rig.openPreview()
            runBlocking { rig.previews.watcher.update("ses_a", emptyList()) }
            val ended = open(preview.id)
            assertEquals(HttpStatusCode.Gone, ended.status)
            assertEquals("preview_ended", ended.code())
        }

    @Test
    fun the_eleventh_open_in_a_minute_is_refused() =
        testApplication {
            module()
            val preview = rig.openPreview()
            repeat(10) { assertEquals(HttpStatusCode.OK, open(preview.id).status) }
            val refused = open(preview.id)
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            rig.nowMs += 60_000
            assertEquals(HttpStatusCode.OK, open(preview.id).status)
        }

    @Test
    fun the_route_needs_an_active_device_token() =
        testApplication {
            module()
            val preview = rig.openPreview()
            assertEquals(HttpStatusCode.Unauthorized, open(preview.id, token = null).status)
            runBlocking { rig.devices.service.revoke(rig.deviceId) }
            val revoked = open(preview.id)
            assertEquals(HttpStatusCode.Unauthorized, revoked.status)
            assertEquals("device_revoked", revoked.code())
        }

    @Test
    fun a_restart_ends_every_preview_the_log_shows_open() =
        runBlocking {
            EventLog.open(null, Dispatchers.IO.limitedParallelism(1)).use { log ->
                log.seed()
                val session = TEST_SESSION.id
                log.append(
                    session,
                    EventPayload.PreviewAvailable("pv_1", "https://$PREVIEW_HOST:8443/", "node - 5173", 5173),
                )
                log.append(
                    session,
                    EventPayload.PreviewAvailable("pv_2", "https://$PREVIEW_HOST:8444/", "node - 3000", 3000),
                )
                log.append(session, EventPayload.PreviewEnded("pv_1"))
                assertEquals(listOf(session to "pv_2"), log.openPreviews())

                Previews.endLeftovers(
                    log::openPreviews,
                    { id, payload -> log.append(id, payload) },
                    rig.previews.registry,
                )

                assertEquals(EventPayload.PreviewEnded("pv_2"), log.latest(session, 1).single().payload)
                assertTrue(log.openPreviews().isEmpty())
                assertEquals(OpenResult.Ended, rig.previews.open("pv_2", rig.deviceId))
            }
        }

    @Test
    fun the_log_names_the_sessions_whose_last_list_of_ports_is_not_empty() =
        runBlocking {
            EventLog.open(null, Dispatchers.IO.limitedParallelism(1)).use { log ->
                log.seed()
                val session = TEST_SESSION.id
                val listed = EventPayload.SessionPortsChanged(listOf(OpenPort(5173, "node - 5173")))
                assertTrue(log.sessionsWithOpenPorts().isEmpty())
                log.append(session, listed)
                assertEquals(listOf(session), log.sessionsWithOpenPorts())
                log.append(session, EventPayload.SessionPortsChanged(emptyList()))
                assertTrue(log.sessionsWithOpenPorts().isEmpty())
                log.append(session, listed)
                log.append(session, EventPayload.PreviewEnded("pv_1"))
                assertEquals(listOf(session), log.sessionsWithOpenPorts(), "only the last list counts")
            }
        }

    @Test
    fun opening_a_port_claims_a_slot_and_answers_the_preview() =
        testApplication {
            module()
            rig.ports.listen("ses_a", rig.dev.port)
            val response = openPort(rig.dev.port)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val body = protocolJson.decodeFromString(PortPreviewResponse.serializer(), response.bodyAsText())
            val event = available().single()
            assertEquals(PortPreviewResponse(event.id, event.url, event.label, event.port), body)
            assertEquals("https://$PREVIEW_HOST:8443/", body.url)
            assertEquals(rig.dev.port, body.port)
            assertTrue(audit.single().contains("outcome=claimed"), audit.toString())

            // Asking again answers the same preview and claims nothing more.
            val again =
                protocolJson.decodeFromString(
                    PortPreviewResponse.serializer(),
                    openPort(rig.dev.port).bodyAsText(),
                )
            assertEquals(body, again)
            assertEquals(1, available().size)
            assertEquals(HttpStatusCode.OK, open(body.id).status)
        }

    @Test
    fun a_port_of_another_session_is_not_eligible() =
        testApplication {
            // ADR 0017, attack 1: a page or a link names a port another session listens on.
            module()
            rig.ports.listen("ses_b", rig.dev.port)
            val refused = openPort(rig.dev.port, session = "ses_a")
            assertEquals(HttpStatusCode.NotFound, refused.status)
            assertEquals("port_not_eligible", refused.code())
            assertTrue(available().isEmpty())
            assertTrue(
                rig.previews.registry
                    .all()
                    .isEmpty(),
            )
            // Not a port at all is the same answer.
            assertEquals("port_not_eligible", openPort(-1).code())
        }

    @Test
    fun the_bridge_port_and_a_slots_port_are_never_eligible() =
        testApplication {
            // ADR 0017, attack 2: pane output links to the bridge or to a slot's local port.
            module()
            val slotPort = rig.slots.first().localPort
            rig.ports.reserved = setOf(BRIDGE_PORT, slotPort)
            rig.ports.listen("ses_a", BRIDGE_PORT)
            rig.ports.listen("ses_a", slotPort)
            for (port in listOf(BRIDGE_PORT, slotPort)) {
                val refused = openPort(port)
                assertEquals(HttpStatusCode.NotFound, refused.status, "port $port")
                assertEquals("port_not_eligible", refused.code())
            }
            assertTrue(
                rig.previews.registry
                    .all()
                    .isEmpty(),
            )
        }

    @Test
    fun with_every_slot_in_use_the_answer_lists_the_previews_and_closes_none() =
        testApplication {
            module()
            val first = rig.openPreview(port = rig.dev.port)
            rig.nowMs += 1_000
            val second = rig.openPreview(port = 3000)
            rig.ports.listen("ses_b", 4000)

            val busy = openPort(4000, session = "ses_b")
            assertEquals(HttpStatusCode.Conflict, busy.status)
            val body = protocolJson.decodeFromString(SlotsBusyError.serializer(), busy.bodyAsText())
            assertEquals("slots_busy", body.error.code)
            assertEquals(
                setOf(
                    BusyPreview(first.id, "ses_a", rig.dev.port, first.label, rig.nowMs - 1_000),
                    BusyPreview(second.id, "ses_a", 3000, second.label, rig.nowMs),
                ),
                body.previews.toSet(),
            )
            assertEquals(
                2,
                rig.previews.registry
                    .all()
                    .size,
            )
            assertTrue(rig.events.none { it.second is EventPayload.PreviewEnded })
        }

    @Test
    fun closing_frees_the_slot_and_closing_again_is_fine() =
        testApplication {
            module()
            val preview = rig.openPreview()
            assertEquals(HttpStatusCode.NoContent, closePreview(preview.id).status)
            assertTrue(
                rig.previews.registry
                    .all()
                    .isEmpty(),
            )
            assertEquals(listOf(preview.id), rig.events.mapNotNull { (it.second as? EventPayload.PreviewEnded)?.id })
            assertEquals(HttpStatusCode.NoContent, closePreview(preview.id).status)
            assertEquals(1, rig.events.count { it.second is EventPayload.PreviewEnded })
            val unknown = closePreview("pv_nothing")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertEquals("unknown_preview", unknown.code())
        }

    @Test
    fun the_eleventh_close_in_a_minute_is_refused() =
        testApplication {
            module()
            val preview = rig.openPreview()
            repeat(10) { assertEquals(HttpStatusCode.NoContent, closePreview(preview.id).status) }
            val refused = closePreview(preview.id)
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            rig.nowMs += 60_000
            assertEquals(HttpStatusCode.NoContent, closePreview(preview.id).status)
        }

    @Test
    fun ending_a_preview_forgets_its_tickets_and_cookies() =
        testApplication {
            module()
            val preview = rig.openPreview()
            val cookie = rig.enter(preview).substringAfter('=')
            val unused = rig.ticketPath(preview).substringAfter("ticket=")
            assertEquals(rig.deviceId, rig.previews.tickets.deviceFor(cookie, preview.id))

            assertEquals(HttpStatusCode.NoContent, closePreview(preview.id).status)

            assertEquals(null, rig.previews.tickets.deviceFor(cookie, preview.id))
            val swapped = runBlocking { rig.previews.tickets.swap(unused, preview.id) { true } }
            assertEquals(Redemption.Refused(Redemption.UNKNOWN, null), swapped)
        }

    @Test
    fun the_eleventh_port_opened_in_a_minute_is_refused() =
        testApplication {
            // ADR 0017, attack 5: a flood of Open taps from one device.
            module()
            rig.ports.listen("ses_a", rig.dev.port)
            repeat(10) { assertEquals(HttpStatusCode.OK, openPort(rig.dev.port).status) }
            val refused = openPort(rig.dev.port)
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            rig.nowMs += 60_000
            assertEquals(HttpStatusCode.OK, openPort(rig.dev.port).status)
        }

    @Test
    fun through_the_bridges_own_module_each_404_keeps_its_code() {
        // The real module shapes errors, and it replaced a plain 404 body once. The app branches on these codes.
        BridgeFixture(dir.resolve("data")).use { fixture ->
            testApplication {
                application {
                    bridgeModule(
                        "test",
                        fixture.log,
                        fixture.sessions,
                        testSecurity(),
                        previews = rig.previews,
                        deviceOf = { rig.deviceId },
                    )
                }

                suspend fun post(path: String) =
                    client.post(path) {
                        header(HttpHeaders.Host, "127.0.0.1")
                        header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
                    }
                rig.ports.listen("ses_b", rig.dev.port)
                val notEligible = post("/sessions/ses_a/ports/${rig.dev.port}/preview")
                assertEquals(HttpStatusCode.NotFound, notEligible.status)
                assertEquals("port_not_eligible", notEligible.code())
                for (path in listOf("/previews/pv_nothing/open", "/previews/pv_nothing/close")) {
                    val unknown = post(path)
                    assertEquals(HttpStatusCode.NotFound, unknown.status, path)
                    assertEquals("unknown_preview", unknown.code(), path)
                }
            }
        }
    }

    private companion object {
        const val BRIDGE_PORT = 8740
    }
}
