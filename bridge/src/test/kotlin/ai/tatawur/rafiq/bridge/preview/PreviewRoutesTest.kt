package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.TEST_SESSION
import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.server.BridgeSecurity
import ai.tatawur.rafiq.bridge.server.DevicePrincipalKey
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.server.PerDeviceRateLimit
import ai.tatawur.rafiq.bridge.server.installSecurity
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(60)
class PreviewRoutesTest {
    private val rig = PreviewRig()
    private val audit = CopyOnWriteArrayList<String>()

    @AfterEach
    fun close() = rig.close()

    private fun ApplicationTestBuilder.module() {
        application {
            install(ContentNegotiation) { json(protocolJson) }
            installSecurity(BridgeSecurity("127.0.0.1", emptyList(), rig.devices.service))
            routing {
                previewRoutes(rig.previews, PerDeviceRateLimit(now = { rig.nowMs }), LoggingAuditLog(audit::add)) {
                    it.attributes[DevicePrincipalKey].deviceId
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.open(
        id: String,
        token: String? = rig.deviceToken,
    ): HttpResponse =
        client.post("/previews/$id/open") {
            header(HttpHeaders.Host, "127.0.0.1")
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }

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
                    EventPayload.PreviewAvailable("pv_1", "https://$PREVIEW_HOST:8443/", "node on port 5173", 5173),
                )
                log.append(
                    session,
                    EventPayload.PreviewAvailable("pv_2", "https://$PREVIEW_HOST:8444/", "node on port 3000", 3000),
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
}
