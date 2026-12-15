package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_MAIN_THREAD
import ai.tatawur.rafiq.bridge.TEST_SESSION
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.protocol.api.SignInRefusedError
import ai.tatawur.rafiq.protocol.api.SignInRequest
import ai.tatawur.rafiq.protocol.api.SignInStartResponse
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
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import kotlin.test.assertTrue

/**
 * `POST /sessions/{id}/sign-in` end to end in the test host: a sign-in link tapped in a session (ADR 0017, part 3).
 * The flow opens by ADR 0015's rules, so ADR 0017's attack 4 (a `redirect_uri` port of another session, or of
 * nothing) is refused here, and attack 5 (a flood from one device) meets the callback route's limit. After each test,
 * no log line, audit line or answer holds the tapped URL or its state.
 */
@Timeout(60)
class SignInStartRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val tool = FakeTool(loopback)
    private val ports = FakeSessionPorts(reserved = setOf(BRIDGE_PORT))
    private val clock = AtomicLong(START_MS)
    private val audit = CopyOnWriteArrayList<String>()
    private val answers = CopyOnWriteArrayList<String>()
    private val logs = LogCapture()
    private lateinit var fixture: BridgeFixture

    @AfterEach
    fun close() {
        logs.close()
        tool.close()
        if (::fixture.isInitialized) {
            val everything = logs.text() + audit + answers
            assertEquals(null, everything.firstOrNull { STATE in it || "accounts.example.com/o/" in it }, "URL leaked")
            fixture.close()
        }
    }

    private fun started(
        redirects: Boolean = true,
        maxOpen: Int = AuthFlows.DEFAULT_MAX_OPEN,
        test: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) = testApplication {
        fixture = BridgeFixture(dir.resolve("data"))
        runBlocking {
            fixture.log.seed()
            fixture.log.createSession(
                TEST_SESSION.copy(id = OTHER_SESSION),
                "ref-2",
                TEST_MAIN_THREAD.copy(sessionId = OTHER_SESSION),
            )
        }
        val flows =
            AuthFlows(
                ports = ports,
                redirects = redirects,
                maxOpen = maxOpen,
                emit = { session, payload -> fixture.log.append(session, payload) },
                nowMs = clock::get,
            )
        val limit = CallbackRateLimit(nowMs = clock::get)
        val callbacks = AuthCallbacks(flows, ports, LoopbackRelay(), LoggingAuditLog(audit::add), limit)
        val starts =
            SignInStarts(
                flows = flows,
                sessionExists = { id -> fixture.sessions.sessions().any { it.id == id } },
                append = { id, payload -> fixture.log.append(id, payload) },
                limit = limit,
                audit = LoggingAuditLog(audit::add),
            )
        application {
            bridgeModule(
                "test",
                fixture.log,
                fixture.sessions,
                testSecurity(),
                signIns = callbacks,
                signInStarts = starts,
                deviceOf = { it.request.headers[DEVICE_HEADER] ?: "dev_phone1" },
            )
        }
        val http = createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") } }
        test(http)
    }

    private fun signInUrl(port: Int = tool.port) =
        "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=$STATE" +
            "&redirect_uri=http%3A%2F%2Flocalhost%3A$port%2Fcallback"

    private suspend fun HttpClient.signIn(
        url: String,
        session: String = SESSION,
        device: String? = null,
    ): HttpResponse =
        post("/sessions/$session/sign-in") {
            contentType(ContentType.Application.Json)
            device?.let { header(DEVICE_HEADER, it) }
            setBody(protocolJson.encodeToString(SignInRequest.serializer(), SignInRequest(url)))
        }.also { answers += it.bodyAsText() }

    private suspend fun HttpResponse.refusal(): SignInRefusal {
        val body = protocolJson.decodeFromString(SignInRefusedError.serializer(), bodyAsText())
        assertEquals("sign_in_refused", body.error.code)
        return body.refusal
    }

    private suspend fun HttpResponse.code(): String =
        Json
            .parseToJsonElement(bodyAsText())
            .jsonObject
            .getValue("error")
            .jsonObject
            .getValue("code")
            .jsonPrimitive.content

    private suspend fun signInsInLog(): List<EventPayload.AuthRequired> =
        fixture.log
            .after(SESSION, 0, LIMIT)
            .map { it.payload }
            .filterIsInstance<EventPayload.AuthRequired>()

    @Test
    fun a_tapped_sign_in_on_a_port_of_the_session_opens_a_flow_and_answers_its_id() =
        started { http ->
            ports.listen(SESSION, tool.port)

            val response = http.signIn(signInUrl())

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val authId = protocolJson.decodeFromString(SignInStartResponse.serializer(), response.bodyAsText()).authId
            val required = signInsInLog().single()
            assertEquals(authId, required.id)
            assertEquals(AuthKind.REDIRECT, required.kind)
            assertEquals(tool.port, required.callbackPort)
            assertEquals("accounts.example.com", required.provider)
            val line = audit.single()
            listOf("Sign-in start:", "device=dev_phone1", "session=$SESSION", "auth=$authId", "outcome=started")
                .forEach { assertTrue(it in line, "audit line has $it: $line") }
            assertTrue(!tool.wasContacted(), "nothing is sent to the port")
        }

    @Test
    fun the_card_names_the_provider_as_for_a_sign_in_an_agent_reports() =
        started { http ->
            ports.listen(SESSION, tool.port)
            val url = signInUrl().replace("https://accounts.example.com/", "https://Accounts.Example.COM./")

            assertEquals(HttpStatusCode.OK, http.signIn(url).status)

            assertEquals("accounts.example.com", signInsInLog().single().provider)
        }

    @Test
    fun a_redirect_port_of_another_session_or_of_nothing_opens_nothing() =
        started { http ->
            // ADR 0017, attack 4.
            ports.listen("ses_other", tool.port)
            assertEquals(HttpStatusCode.UnprocessableEntity, http.signIn(signInUrl()).status)
            assertEquals(SignInRefusal.PORT_NOT_IN_SESSION, http.signIn(signInUrl()).refusal())
            assertEquals(SignInRefusal.PORT_NOT_LISTENING, http.signIn(signInUrl(port = tool.port + 1)).refusal())
            assertEquals(SignInRefusal.PORT_RESERVED, http.signIn(signInUrl(port = BRIDGE_PORT)).refusal())

            assertTrue(signInsInLog().isEmpty())
            assertTrue(audit.all { "outcome=sign_in_refused:" in it && "auth=-" in it }, audit.toString())
            assertTrue("outcome=sign_in_refused:port_not_in_session" in audit.first())
            assertTrue(!tool.wasContacted())
        }

    @Test
    fun a_link_that_is_not_a_redirect_sign_in_is_refused_by_kind() =
        started { http ->
            ports.listen(SESSION, tool.port)
            val loopback = "redirect_uri=http%3A%2F%2Flocalhost%3A${tool.port}"
            val elsewhere = "redirect_uri=http%3A%2F%2Fevil.test%3A${tool.port}"
            for (url in listOf(
                "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=$STATE",
                "http://accounts.example.com/o/oauth2/auth?state=$STATE&$loopback",
                "https://192.0.2.10/o/oauth2/auth?state=$STATE&$loopback",
                "https://accounts.example.com/o/oauth2/auth?state=$STATE&$elsewhere",
            )) {
                assertEquals(SignInRefusal.NOT_A_REDIRECT_SIGN_IN, http.signIn(url).refusal(), url.take(60))
            }
            assertTrue(signInsInLog().isEmpty())
        }

    @Test
    fun with_the_relay_off_the_route_says_so() =
        started(redirects = false) { http ->
            ports.listen(SESSION, tool.port)
            assertEquals(SignInRefusal.RELAY_OFF, http.signIn(signInUrl()).refusal())
        }

    @Test
    fun an_unknown_session_is_404() =
        started { http ->
            val response = http.signIn(signInUrl(), session = "ses_nothing")
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("session_not_found", response.code())
        }

    @Test
    fun sign_ins_and_callbacks_share_one_limit_per_device() =
        started { http ->
            // ADR 0017, attack 5: a flood of sign-in posts from one device.
            repeat(5) { assertEquals(HttpStatusCode.UnprocessableEntity, http.signIn(signInUrl()).status) }
            repeat(5) {
                http.post("/auth/auth_nothing/callback") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"url":"http://localhost:1/x"}""")
                }
            }

            val refused = http.signIn(signInUrl())
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            assertTrue("outcome=too_many_attempts" in audit.last(), audit.last())
            // Another device has its own budget.
            assertEquals(HttpStatusCode.UnprocessableEntity, http.signIn(signInUrl(), device = "dev_phone2").status)
            clock.addAndGet(MINUTE_MS)
            assertEquals(HttpStatusCode.UnprocessableEntity, http.signIn(signInUrl()).status)
        }

    @Test
    fun a_session_that_opened_six_sign_ins_this_minute_gets_429() =
        started { http ->
            // Rule 8 of AuthFlows: the session's own flow rate. It answers as the rate limit does.
            ports.listen(SESSION, tool.port)
            repeat(AuthFlows.DEFAULT_MAX_OPENS_PER_MINUTE) { n ->
                assertEquals(HttpStatusCode.OK, http.signIn(signInUrl(), device = "dev_$n").status)
            }

            val refused = http.signIn(signInUrl(), device = "dev_fresh")
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            assertTrue("outcome=too_many_attempts" in audit.last(), audit.last())
        }

    @Test
    fun a_bridge_with_its_most_sign_ins_open_gets_429() =
        started(maxOpen = 1) { http ->
            // Rule 7 of AuthFlows: open flows across the bridge. Another session's open flow fills it.
            ports.listen(OTHER_SESSION, tool.port + 1)
            ports.listen(SESSION, tool.port)
            assertEquals(
                HttpStatusCode.OK,
                http.signIn(signInUrl(port = tool.port + 1), session = OTHER_SESSION).status,
            )

            val refused = http.signIn(signInUrl())
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            assertEquals("too_many_attempts", refused.code())
            assertEquals("60", refused.headers[HttpHeaders.RetryAfter])
            assertTrue(signInsInLog().isEmpty(), "nothing opened in the refused session")
        }

    private companion object {
        const val OTHER_SESSION = "ses_2"
        const val SESSION = "ses_1"
        const val BRIDGE_PORT = 8740
        const val START_MS = 1_000_000L
        const val MINUTE_MS = 60_000L
        const val LIMIT = 1000
        const val DEVICE_HEADER = "X-Test-Device"
        const val STATE = "st-placeholder-state"
    }
}
