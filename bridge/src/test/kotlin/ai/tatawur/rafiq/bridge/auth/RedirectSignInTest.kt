package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.agent.acp.AcpEventMapper
import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Finding a localhost-redirect sign-in in an ACP command's output, and opening it once through [AuthFlows]. */
@OptIn(ExperimentalCoroutinesApi::class)
class RedirectSignInTest {
    private val ports = FakeSessionPorts()
    private val emitted = CopyOnWriteArrayList<Pair<String, EventPayload>>()
    private val signIn =
        "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=st-1" +
            "&redirect_uri=http%3A%2F%2Flocalhost%3A$PORT%2Fcallback"

    private fun TestScope.mapper(): AcpEventMapper {
        val flows =
            AuthFlows(
                ports = ports,
                emit = { session, payload -> emitted += session to payload },
                scope = backgroundScope,
                nowMs = { testScheduler.currentTime },
            )
        return AcpEventMapper(SESSION, Path.of("/work/weather-app"), newId = { "id" }, flows = flows).also {
            it.threads.rootAcpSessionId = ROOT
        }
    }

    @Test
    fun the_detector_finds_a_sign_in_url_with_a_loopback_redirect_uri() {
        val found = RedirectSignInDetector.detect("Go to the following link in your browser:\n\n    $signIn.\n")

        assertEquals(signIn, found?.url)
        assertEquals("accounts.example.com", found?.provider)
    }

    @Test
    fun the_detector_ignores_urls_without_a_loopback_callback() {
        assertNull(RedirectSignInDetector.detect("Open https://accounts.example.com/o/oauth2/auth?client_id=x"))
        assertNull(RedirectSignInDetector.detect("http://accounts.example.com/auth?redirect_uri=http://localhost:1/"))
        assertNull(
            RedirectSignInDetector.detect("https://accounts.example.com/auth?redirect_uri=http://evil.test:8085/"),
        )
    }

    @Test
    fun a_running_command_that_prints_a_redirect_sign_in_opens_one_card_with_its_port() =
        runTest {
            ports.listen(SESSION, PORT)
            val mapper = mapper()

            mapper.sessionUpdate(ROOT, toolCall("in_progress", "Go to:\n$signIn"), null)
            mapper.sessionUpdate(ROOT, toolCall("in_progress", "Go to:\n$signIn\nWaiting..."), null)
            runCurrent()

            val card = emitted.map { it.second }.filterIsInstance<EventPayload.AuthRequired>().single()
            assertEquals(AuthKind.REDIRECT, card.kind)
            assertEquals(PORT, card.callbackPort)
            assertEquals(signIn, card.url)
            assertTrue(emitted.all { it.first == SESSION })

            val ended = mapper.sessionEnded().filterIsInstance<EventPayload.AuthResolved>()
            assertEquals(listOf(EventPayload.AuthResolved(card.id, AuthOutcome.CANCELLED)), ended)
        }

    @Test
    fun output_of_a_finished_command_opens_nothing() =
        runTest {
            ports.listen(SESSION, PORT)
            val mapper = mapper()

            mapper.sessionUpdate(ROOT, toolCall("completed", "Go to:\n$signIn"), null)
            runCurrent()

            assertTrue(emitted.isEmpty())
        }

    private fun toolCall(
        status: String,
        text: String,
    ) = Json
        .parseToJsonElement(
            """
            {"sessionUpdate":"tool_call","toolCallId":"call_001","title":"weather-cli login","kind":"execute",
             "status":"$status","content":[{"type":"content","content":{"type":"text","text":${Json.encodeToString(
                text,
            )}}}]}
            """.trimIndent(),
        ).jsonObject

    private companion object {
        const val SESSION = "ses_1"
        const val PORT = 8085
        const val ROOT = "sess_root"
    }
}
