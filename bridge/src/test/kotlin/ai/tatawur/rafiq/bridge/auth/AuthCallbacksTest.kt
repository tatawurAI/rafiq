package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A claimed callback always settles its flow, however the delivery ends. */
@Timeout(30)
class AuthCallbacksTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val tool = FakeTool(loopback)
    private val ports = FakeSessionPorts().apply { listen("ses_a", tool.port) }
    private val emitted = CopyOnWriteArrayList<EventPayload>()
    private val flows = AuthFlows(ports = ports, emit = { _, payload -> emitted += payload })
    private val audit = CopyOnWriteArrayList<String>()

    @AfterEach
    fun close() = tool.close()

    private fun callbacks(relay: LoopbackRelay) = AuthCallbacks(flows, ports, relay, LoggingAuditLog { audit += it })

    private fun body() = """{"url":"http://localhost:${tool.port}/callback?code=c-abc&state=st-123"}""".toByteArray()

    @Test
    fun a_phone_that_drops_its_request_mid_relay_still_gets_the_flow_settled() =
        runBlocking {
            tool.answer(null)
            val callbacks = callbacks(LoopbackRelay(500.milliseconds, 1500.milliseconds))
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            val delivery = async(Dispatchers.Default) { callbacks.deliver("dev_1", opened.id, body()) }
            withTimeout(5_000) { while (tool.requests.isEmpty()) delay(10) }
            delivery.cancelAndJoin()

            // Settled at once with its outcome, not left used until it expires, and the attempt is audited.
            assertEquals(
                listOf<EventPayload>(EventPayload.AuthResolved(opened.id, AuthOutcome.FAILED)),
                emitted.toList(),
            )
            assertEquals(1, audit.count { "auth=${opened.id}" in it })
        }

    @Test
    fun a_relay_that_throws_after_the_claim_closes_the_flow_as_failed() =
        runBlocking {
            val callbacks = callbacks(LoopbackRelay(ioDispatcher = Broken))
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            val thrown = runCatching { callbacks.deliver("dev_1", opened.id, body()) }

            assertTrue(thrown.isFailure)
            assertEquals(
                listOf<EventPayload>(EventPayload.AuthResolved(opened.id, AuthOutcome.FAILED)),
                emitted.toList(),
            )
        }

    private fun signInUrl() =
        "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=st-123" +
            "&redirect_uri=http%3A%2F%2Flocalhost%3A${tool.port}%2Fcallback"

    /** A dispatcher that cannot run anything, so the relay throws once the flow is claimed. */
    private object Broken : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ): Unit = error("no thread to run on")
    }
}
