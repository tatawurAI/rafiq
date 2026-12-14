package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * `POST /auth/{id}/callback` end to end in the test host, with a real tool listening on loopback and a bystander on
 * another port. Every attack on the relay in ADR 0015 that reaches the route is here. After each test, nothing that
 * was logged, audited, stored as an event or answered holds the callback URL, its code or its state (attack 44).
 */
@Timeout(60)
class AuthRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val tool = FakeTool(loopback)
    private val bystander = FakeTool(loopback)
    private val ports = FakeSessionPorts(reserved = setOf(BRIDGE_PORT))
    private val clock = AtomicLong(START_MS)
    private val audit = CopyOnWriteArrayList<String>()
    private val answers = CopyOnWriteArrayList<String>()
    private val logs = LogCapture()
    private lateinit var fixture: BridgeFixture
    private lateinit var flows: AuthFlows

    @AfterEach
    fun close() {
        logs.close()
        tool.close()
        bystander.close()
        if (::fixture.isInitialized) {
            assertNoSecretAnywhere()
            fixture.close()
        }
    }

    private fun relayed(
        enabled: Boolean = true,
        exchangeMs: Long = 2_000,
        test: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) = testApplication {
        fixture = BridgeFixture(dir.resolve("data"))
        runBlocking { fixture.log.seed() }
        flows =
            AuthFlows(
                ports = ports,
                emit = { session, payload -> fixture.log.append(session, payload) },
                nowMs = clock::get,
            )
        val relay = LoopbackRelay(connectTimeout = 500.milliseconds, exchangeTimeout = exchangeMs.milliseconds)
        val callbacks =
            AuthCallbacks(flows, ports, relay, LoggingAuditLog(audit::add), CallbackRateLimit(nowMs = clock::get))
        application {
            bridgeModule(
                "test",
                fixture.log,
                fixture.sessions,
                testSecurity(),
                signIns = callbacks.takeIf { enabled },
                deviceOf = { it.request.headers[DEVICE_HEADER] ?: "dev_phone1" },
            )
        }
        val http = createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") } }
        test(http)
    }

    /** Opens a redirect flow in `ses_1` whose tool waits on [port] at `/callback` with [STATE]. */
    private suspend fun openFlow(port: Int = tool.port): String {
        ports.listen(SESSION, port)
        val signIn =
            "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=$STATE" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A$port%2Fcallback"
        return assertIs<AuthFlows.Opened>(flows.openRedirect(SESSION, "example.com", signIn)).id
    }

    private fun callbackUrl(port: Int = tool.port) = "http://localhost:$port/callback?code=$CODE&state=$STATE"

    private suspend fun HttpClient.callback(
        id: String,
        url: String,
        device: String? = null,
    ): HttpResponse =
        post("/auth/$id/callback") {
            contentType(ContentType.Application.Json)
            device?.let { header(DEVICE_HEADER, it) }
            setBody(buildJsonObject { put("url", JsonPrimitive(url)) }.toString())
        }.also { answers += it.bodyAsText() }

    private suspend fun HttpResponse.code(): String =
        Json
            .parseToJsonElement(bodyAsText())
            .jsonObject
            .getValue("error")
            .jsonObject
            .getValue("code")
            .jsonPrimitive.content

    private suspend fun resolved(): List<EventPayload.AuthResolved> =
        fixture.log
            .after(SESSION, 0, LIMIT)
            .map { it.payload }
            .filterIsInstance<EventPayload.AuthResolved>()

    @Test
    fun the_caught_redirect_reaches_the_tool_once_and_only_its_status_comes_back() =
        relayed { http ->
            tool.answer("HTTP/1.1 200 OK\r\nSet-Cookie: tool=tool-secret\r\n\r\ntool-secret page")
            val id = openFlow()

            val response = http.callback(id, callbackUrl())

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("""{"delivered":true,"upstream_status":200}""", response.bodyAsText())
            assertEquals("GET /callback?code=$CODE&state=$STATE HTTP/1.1", tool.requests.single().first())
            assertEquals(listOf(EventPayload.AuthResolved(id, AuthOutcome.COMPLETED)), resolved())
            val line = audit.single()
            listOf("device=dev_phone1", "session=$SESSION", "auth=$id", "provider=example.com", "port=${tool.port}")
                .forEach { assertTrue(it in line, "audit line has $it") }
            assertTrue("outcome=delivered:200" in line)
            assertFalse(bystander.wasContacted())
            assertTrue(answers.none { "tool-secret" in it }, "18: nothing of the tool's answer reaches the phone")
        }

    @Test
    fun a_redirect_that_breaks_the_url_rules_is_400_and_nothing_is_sent() =
        relayed { http ->
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            val id = openFlow()
            val refused =
                listOf(
                    "http://169.254.169.254/latest/meta-data/",
                    callbackUrl(bystander.port),
                    "http://localtest.me:${tool.port}/callback?code=$CODE&state=$STATE",
                    "http://localhost@evil.test:${tool.port}/callback?code=$CODE&state=$STATE",
                    "http://2130706433:${tool.port}/callback?code=$CODE&state=$STATE",
                    "https://localhost:${tool.port}/callback?code=$CODE&state=$STATE",
                    "http://localhost:${tool.port}/callback?code=$CODE%0d%0aX-Injected:1&state=$STATE",
                    "http://localhost:${tool.port}/callback?code=$CODE&state=$STATE#frag",
                    "http://localhost:${tool.port}/callback/../admin?code=$CODE&state=$STATE",
                    "http://localhost:${tool.port}/callback?code=$CODE",
                    "http://localhost:${tool.port}/callback?code=$CODE&state=$STATE&state=$STATE",
                    callbackUrl() + "&pad=" + "a".repeat(4096),
                )

            for ((n, url) in refused.withIndex()) {
                // One device per URL, so the rate limit does not end the table early.
                val response = http.callback(id, url, device = "dev_$n")
                assertEquals(HttpStatusCode.BadRequest, response.status, url.take(80))
                assertEquals("invalid_callback_url", response.code())
            }

            assertTrue(tool.requests.isEmpty())
            assertFalse(bystander.wasContacted())
            assertEquals(
                HttpStatusCode.OK,
                http.callback(id, callbackUrl()).status,
                "a bad URL does not spend the flow",
            )
        }

    @Test
    fun a_body_over_8_kib_is_413_and_a_body_that_is_not_the_json_is_400() =
        relayed { http ->
            val id = openFlow()

            val big = http.callback(id, callbackUrl() + "&pad=" + "a".repeat(9 * 1024))
            val notJson =
                http.post("/auth/$id/callback") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"link":"${callbackUrl()}"}""")
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, big.status)
            assertEquals("payload_too_large", big.code())
            assertEquals(HttpStatusCode.BadRequest, notJson.status)
            assertEquals("invalid_body", notJson.code())
            assertTrue(tool.requests.isEmpty())
        }

    @Test
    fun a_streamed_body_over_8_kib_without_a_length_is_413_too() =
        relayed { http ->
            val id = openFlow()
            val bytes = """{"url":"${callbackUrl()}&pad=${"a".repeat(9 * 1024)}"}""".toByteArray()

            val response =
                http.post("/auth/$id/callback") {
                    setBody(
                        object : OutgoingContent.WriteChannelContent() {
                            override val contentType = ContentType.Application.Json

                            override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeFully(bytes)
                        },
                    )
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertTrue(tool.requests.isEmpty())
        }

    @Test
    fun a_callback_port_that_became_rafiqs_own_or_another_processes_is_403() =
        relayed { http ->
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            val id = openFlow()

            // 12: the tool went away and something outside the session took the port.
            ports.stop(SESSION, tool.port)
            ports.listenElsewhere(tool.port)
            val takenOver = http.callback(id, callbackUrl())
            // 11: the port is now one of Rafiq's own.
            ports.reserved = setOf(BRIDGE_PORT, tool.port)
            val reserved = http.callback(id, callbackUrl())

            assertEquals(HttpStatusCode.Forbidden, takenOver.status)
            assertEquals("callback_target_refused", takenOver.code())
            assertEquals(HttpStatusCode.Forbidden, reserved.status)
            assertTrue(tool.requests.isEmpty())
            assertEquals(
                listOf(SESSION to tool.port, SESSION to tool.port),
                ports.checks.drop(1),
                "looked again at each call",
            )
        }

    @Test
    fun any_paired_device_may_finish_a_flow_and_it_goes_to_the_flows_session_only() =
        relayed { http ->
            // 13: the device is looking at another session. The session comes from the flow.
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            val id = openFlow()

            val response = http.callback(id, callbackUrl(), device = "dev_tablet")

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, tool.requests.size)
            assertTrue("device=dev_tablet" in audit.single())
        }

    @Test
    fun a_replay_in_sequence_is_409() =
        relayed { http ->
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            val id = openFlow()

            http.callback(id, callbackUrl())
            val again = http.callback(id, callbackUrl())

            assertEquals(HttpStatusCode.Conflict, again.status)
            assertEquals("auth_already_used", again.code())
            assertEquals(1, tool.requests.size)
        }

    @Test
    fun of_twenty_parallel_callbacks_exactly_one_reaches_the_tool() =
        relayed { http ->
            // 14
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            val id = openFlow()

            val statuses =
                coroutineScope {
                    (1..20).map { n -> async { http.callback(id, callbackUrl(), device = "dev_$n").status } }.awaitAll()
                }

            assertEquals(1, statuses.count { it == HttpStatusCode.OK })
            assertEquals(19, statuses.count { it == HttpStatusCode.Conflict })
            assertEquals(1, tool.requests.size)
            assertEquals(listOf(EventPayload.AuthResolved(id, AuthOutcome.COMPLETED)), resolved())
        }

    @Test
    fun a_flow_that_expired_was_superseded_or_whose_session_ended_is_410() =
        relayed { http ->
            tool.answer("HTTP/1.1 200 OK\r\n\r\n")
            // 15: past its expiry.
            val expired = openFlow()
            clock.addAndGet(10.minutes.inWholeMilliseconds)
            val late = http.callback(expired, callbackUrl())
            // 23: replaced by a newer one.
            val first = openFlow()
            openFlow()
            val superseded = http.callback(first, callbackUrl())
            // 15: its session ended.
            val ended = openFlow()
            flows.closeSession(SESSION, AuthOutcome.CANCELLED)
            val afterEnd = http.callback(ended, callbackUrl())

            for (response in listOf(late, superseded, afterEnd)) {
                assertEquals(HttpStatusCode.Gone, response.status)
                assertEquals("auth_expired", response.code())
            }
            assertTrue(tool.requests.isEmpty())
        }

    @Test
    fun an_unknown_id_or_a_device_code_id_is_404() =
        relayed { http ->
            val deviceCode = assertNotNull(flows.openDeviceCode(SESSION, "GitHub", GITHUB, "WDJB-MJHT")).id

            val unknown = http.callback("auth_nothing", callbackUrl())
            val notRedirect = http.callback(deviceCode, callbackUrl())

            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertEquals("unknown_auth", unknown.code())
            assertEquals("unknown_auth", notRedirect.code())
        }

    @Test
    fun a_redirect_from_the_tool_is_its_answer_and_the_flow_is_spent() =
        relayed { http ->
            // 16
            tool.answer("HTTP/1.1 302 Found\r\nLocation: http://localhost:${bystander.port}/\r\n\r\n")
            val id = openFlow()

            val response = http.callback(id, callbackUrl())

            assertEquals("""{"delivered":true,"upstream_status":302}""", response.bodyAsText())
            assertFalse(bystander.wasContacted())
            assertEquals(listOf(EventPayload.AuthResolved(id, AuthOutcome.COMPLETED)), resolved())
        }

    @Test
    fun a_tool_that_never_answers_is_502_and_the_flow_is_spent() =
        relayed(exchangeMs = 300) { http ->
            // 17
            tool.answer(null)
            val id = openFlow()

            val response = http.callback(id, callbackUrl())

            assertEquals(HttpStatusCode.BadGateway, response.status)
            assertEquals("callback_unreachable", response.code())
            assertEquals(listOf(EventPayload.AuthResolved(id, AuthOutcome.FAILED)), resolved())
            assertEquals(HttpStatusCode.Conflict, http.callback(id, callbackUrl()).status)
        }

    @Test
    fun a_tool_that_refuses_the_connection_leaves_the_flow_open_for_another_try() =
        relayed { http ->
            val id = openFlow()
            val port = tool.port
            tool.close()

            val refused = http.callback(id, callbackUrl(port))

            assertEquals(HttpStatusCode.BadGateway, refused.status)
            assertTrue(resolved().isEmpty())
            assertEquals(HttpStatusCode.BadGateway, http.callback(id, callbackUrl(port)).status, "still open")
        }

    @Test
    fun the_eleventh_call_from_one_device_in_a_minute_is_429_before_any_work() =
        relayed { http ->
            // 21
            val responses = (1..11).map { http.callback("auth_nothing", callbackUrl()) }
            val other = http.callback("auth_nothing", callbackUrl(), device = "dev_tablet")

            assertEquals(List(10) { HttpStatusCode.NotFound }, responses.take(10).map { it.status })
            assertEquals(HttpStatusCode.TooManyRequests, responses.last().status)
            assertEquals("too_many_attempts", responses.last().code())
            assertEquals("60", responses.last().headers[HttpHeaders.RetryAfter])
            assertEquals(HttpStatusCode.NotFound, other.status, "another device has its own count")
            clock.addAndGet(60_000)
            assertEquals(HttpStatusCode.NotFound, http.callback("auth_nothing", callbackUrl()).status)
        }

    @Test
    fun without_a_device_token_the_route_answers_401_and_does_nothing() =
        relayed { _ ->
            // 20: the same security as every route.
            val id = openFlow()
            val anonymous = createClient { }.post("/auth/$id/callback") { setBody("""{"url":"${callbackUrl()}"}""") }

            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
            assertTrue(audit.isEmpty())
        }

    @Test
    fun with_the_relay_off_the_route_does_not_exist() =
        relayed(enabled = false) { http ->
            val id = openFlow()

            val response = http.callback(id, callbackUrl())

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("not_found", response.code())
        }

    /** Attack 44: no log line, audit line, stored event or answer holds the callback URL, its code or its state. */
    private fun assertNoSecretAnywhere() {
        val events =
            runBlocking { fixture.log.after(SESSION, 0, LIMIT) }.map { protocolJson.encodeToString(it.payload) }
        val everything = logs.text() + audit + events + answers
        for (secret in listOf(CODE, "code=", "/callback?")) {
            val leak = everything.firstOrNull { secret in it }
            assertEquals(null, leak, "$secret leaked")
        }
        // The state is in the sign-in URL of auth_required on purpose. It must be nowhere else.
        assertEquals(null, (logs.text() + audit + answers).firstOrNull { STATE in it }, "the state leaked")
    }

    private companion object {
        const val SESSION = "ses_1"
        const val BRIDGE_PORT = 8740
        const val START_MS = 1_000_000L
        const val LIMIT = 1000
        const val DEVICE_HEADER = "X-Test-Device"
        const val CODE = "c-placeholder-auth-code"
        const val STATE = "st-placeholder-state"
        const val GITHUB = "https://github.com/login/device"
    }
}
