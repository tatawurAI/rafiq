package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.TEST_SESSION
import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.seed
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The sign-in state machine: what opens, what a callback may claim, and every way a flow closes exactly once. */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthFlowsTest {
    private val ports = FakeSessionPorts(reserved = setOf(BRIDGE_PORT))
    private val emitted = CopyOnWriteArrayList<Pair<String, EventPayload>>()

    private fun TestScope.flows(
        redirects: Boolean = true,
        maxOpen: Int = AuthFlows.DEFAULT_MAX_OPEN,
    ) = AuthFlows(
        ports = ports,
        redirects = redirects,
        emit = { session, payload -> emitted += session to payload },
        scope = backgroundScope,
        nowMs = { testScheduler.currentTime },
        maxOpen = maxOpen,
    )

    @Test
    fun a_redirect_flow_opens_with_its_callback_port_and_an_expiry_of_ten_minutes() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)

            val opened = assertIs<AuthFlows.Opened>(flows().openRedirect("ses_a", "example.com", signInUrl()))

            val required = opened.events.single() as EventPayload.AuthRequired
            assertEquals(AuthKind.REDIRECT, required.kind)
            assertEquals(CALLBACK_PORT, required.callbackPort)
            assertEquals(10.minutes.inWholeMilliseconds, required.expiresAtMs)
            assertTrue(Regex("auth_[A-Za-z0-9_-]{22}").matches(opened.id), "128 random bits, url-safe")
        }

    @Test
    fun an_open_redirect_flows_callback_port_is_never_a_preview_until_it_closes() =
        runTest {
            // 38: live previews ask this before offering a port.
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            assertFalse(flows.isCallbackPort("ses_a", CALLBACK_PORT))

            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            assertTrue(flows.isCallbackPort("ses_a", CALLBACK_PORT))
            assertFalse(flows.isCallbackPort("ses_b", CALLBACK_PORT), "another session's port")
            assertFalse(flows.isCallbackPort("ses_a", CALLBACK_PORT + 1))
            flows.close(opened.id, AuthOutcome.CANCELLED)
            assertFalse(flows.isCallbackPort("ses_a", CALLBACK_PORT))
        }

    @Test
    fun a_used_flows_callback_port_is_never_a_preview_while_its_redirect_is_sent() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            assertIs<AuthFlows.Lookup.Found>(flows.claim(opened.id))

            assertTrue(flows.isCallbackPort("ses_a", CALLBACK_PORT))
            flows.finished(opened.id, AuthOutcome.COMPLETED)
            assertFalse(flows.isCallbackPort("ses_a", CALLBACK_PORT))
        }

    @Test
    fun ids_do_not_repeat() =
        runTest {
            val flows = flows(maxOpen = 1000)
            val ids = (1..500).map { flows.openDeviceCode("ses_$it", "GitHub", GITHUB, "WDJB-MJHT")?.id }
            assertEquals(500, ids.toSet().size)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 22: the sign-in page itself.
            "http://accounts.example.com/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://192.0.2.10/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://localhost/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://user@accounts.example.com/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://accounts.example.com:8443/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://box.example.ts.net/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
            // 22: its redirect_uri.
            "https://accounts.example.com/auth?redirect_uri=https%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Fevil.test%3A8085%2Fcallback",
        ],
    )
    fun a_sign_in_url_that_breaks_the_rules_opens_nothing(url: String) =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)

            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.NOT_A_REDIRECT_SIGN_IN),
                flows().openRedirect("ses_a", "example.com", url),
            )
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 45: a fake device-code page on a private host, an IP literal, http, or with user info.
            "http://github.com/login/device",
            "https://192.0.2.10/login/device",
            "https://localhost/login/device",
            "https://build.internal/login/device",
            "https://box.example.ts.net/login/device",
            "https://user@github.com/login/device",
            "https://github.com:8443/login/device",
        ],
    )
    fun a_device_code_url_that_breaks_the_rules_opens_nothing(url: String) =
        runTest {
            assertNull(flows().openDeviceCode("ses_a", "GitHub", url, "WDJB-MJHT"))
        }

    @Test
    fun a_sign_in_url_over_4096_characters_opens_nothing() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val long = signInUrl() + "&pad=" + "a".repeat(4096)

            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.NOT_A_REDIRECT_SIGN_IN),
                flows().openRedirect("ses_a", "example.com", long),
            )
            assertNull(flows().openDeviceCode("ses_a", "GitHub", "$GITHUB?x=${"a".repeat(4096)}", "WDJB-MJHT"))
        }

    @Test
    fun a_callback_port_that_is_rafiqs_own_or_another_processes_or_silent_opens_nothing() =
        runTest {
            val flows = flows()
            // 11: the bridge's own port.
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORT_RESERVED),
                flows.openRedirect("ses_a", "example.com", signInUrl(port = BRIDGE_PORT)),
            )
            // 12: a database outside the session, and another session's port.
            ports.listenElsewhere(DATABASE_PORT)
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORT_NOT_IN_SESSION),
                flows.openRedirect("ses_a", "example.com", signInUrl(port = DATABASE_PORT)),
            )
            ports.listen("ses_b", CALLBACK_PORT)
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORT_NOT_IN_SESSION),
                flows.openRedirect("ses_a", "example.com", signInUrl()),
            )
            // 3: nothing listens yet.
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORT_NOT_LISTENING),
                flows.openRedirect(
                    "ses_a",
                    "example.com",
                    signInUrl(
                        port =
                            CALLBACK_PORT + 1,
                    ),
                ),
            )
            // 43: ports cannot be listed here.
            ports.unknown += "ses_b"
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORTS_UNKNOWN),
                flows.openRedirect("ses_b", "example.com", signInUrl()),
            )
        }

    @Test
    fun with_the_relay_off_or_no_port_detection_no_redirect_flow_opens() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)

            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.RELAY_OFF),
                flows(redirects = false).openRedirect("ses_a", "example.com", signInUrl()),
            )
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORTS_UNKNOWN),
                AuthFlows().openRedirect("ses_a", "example.com", signInUrl()),
            )
            assertNotNull(
                AuthFlows().openDeviceCode("ses_a", "GitHub", GITHUB, "WDJB-MJHT"),
                "device codes need no port",
            )
        }

    @Test
    fun the_first_rule_broken_is_the_refusal_given() =
        runTest {
            val notASignIn = "https://accounts.example.com/auth"
            // Relay off comes before everything, even with no port detection and a URL that is not a sign-in.
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.RELAY_OFF),
                AuthFlows(redirects = false).openRedirect("ses_a", "example.com", notASignIn),
            )
            // No port detection comes before the URL.
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.PORTS_UNKNOWN),
                AuthFlows().openRedirect("ses_a", "example.com", notASignIn),
            )
            // The URL comes before the port: a reserved port in a URL that is not a sign-in is a URL refusal.
            assertEquals<AuthFlows.RedirectStart>(
                AuthFlows.Refused(RedirectRefusal.NOT_A_REDIRECT_SIGN_IN),
                flows().openRedirect("ses_a", "example.com", signInUrl(port = BRIDGE_PORT).replace("https:", "http:")),
            )
        }

    @Test
    fun a_second_flow_in_a_session_supersedes_the_first_whose_callback_is_then_closed() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val first = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            val second =
                assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl(state = "other")))

            // 23
            assertEquals(EventPayload.AuthResolved(first.id, AuthOutcome.SUPERSEDED), second.events.first())
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Closed, flows.claim(first.id))
            assertIs<AuthFlows.Lookup.Found>(flows.claim(second.id))
        }

    @Test
    fun a_flow_being_delivered_is_not_superseded_and_records_its_real_outcome() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val first = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))
            assertIs<AuthFlows.Lookup.Found>(flows.claim(first.id))

            // The agent prints another sign-in while the first redirect is in flight.
            val second =
                assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl(state = "other")))
            flows.finished(first.id, AuthOutcome.COMPLETED)

            assertIs<EventPayload.AuthRequired>(second.events.single())
            assertEquals(
                listOf("ses_a" to EventPayload.AuthResolved(first.id, AuthOutcome.COMPLETED)),
                emitted.toList(),
            )
            assertIs<AuthFlows.Lookup.Found>(flows.claim(second.id))
        }

    @Test
    fun a_flow_being_delivered_does_not_count_against_the_bridge_limit() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows(maxOpen = 1)
            val first = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))
            assertIs<AuthFlows.Lookup.Found>(flows.claim(first.id))

            assertNotNull(flows.openDeviceCode("ses_b", "GitHub", GITHUB, "WDJB-MJHT"))
        }

    @Test
    fun a_session_opens_at_most_six_flows_a_minute_across_both_kinds() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            LogCapture().use { logs ->
                repeat(3) { assertNotNull(flows.openDeviceCode("ses_a", "GitHub", GITHUB, "WDJB-MJHT")) }
                repeat(2) { assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl())) }
                val sixth = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

                assertNull(flows.openDeviceCode("ses_a", "GitHub", GITHUB, "QRST-UVWX"))
                assertEquals<AuthFlows.RedirectStart>(
                    AuthFlows.Limited,
                    flows.openRedirect("ses_a", "example.com", signInUrl()),
                )
                assertIs<AuthFlows.Lookup.Found>(flows.inspect(sixth.id), "a refused open supersedes nothing")
                assertEquals(2, logs.text().count { "in the last minute" in it }, "one line per refusal")
            }
            assertNotNull(
                flows.openDeviceCode("ses_b", "GitHub", GITHUB, "WDJB-MJHT"),
                "other sessions are not limited",
            )

            advanceTimeBy(60.seconds)
            assertNotNull(flows.openDeviceCode("ses_a", "GitHub", GITHUB, "QRST-UVWX"), "the window moves on")
        }

    @Test
    fun at_most_four_flows_are_open_on_the_bridge() =
        runTest {
            val flows = flows()
            (1..4).forEach { assertNotNull(flows.openDeviceCode("ses_$it", "GitHub", GITHUB, "WDJB-MJHT")) }

            assertNull(flows.openDeviceCode("ses_5", "GitHub", GITHUB, "WDJB-MJHT"))
            assertNotNull(flows.openDeviceCode("ses_1", "GitHub", GITHUB, "QRST-UVWX"), "superseding is not a fifth")
        }

    @Test
    fun a_flow_expires_after_ten_minutes_once_with_an_event() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            advanceTimeBy(10.minutes - 1.seconds)
            runCurrent()
            assertTrue(emitted.isEmpty())
            advanceTimeBy(2.seconds)
            runCurrent()

            assertEquals<List<Pair<String, EventPayload>>>(
                listOf("ses_a" to EventPayload.AuthResolved(opened.id, AuthOutcome.EXPIRED)),
                emitted,
            )
            // 15
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Closed, flows.claim(opened.id))
            assertNull(flows.close(opened.id, AuthOutcome.CANCELLED), "closed once")
        }

    @Test
    fun an_adapter_may_ask_for_a_shorter_expiry_never_a_longer_one() =
        runTest {
            val flows = flows()
            val short = flows.openDeviceCode("ses_a", "GitHub", GITHUB, "WDJB-MJHT", expiresIn = 1.minutes)
            val long = flows.openDeviceCode("ses_b", "GitHub", GITHUB, "WDJB-MJHT", expiresIn = 60.minutes)

            assertEquals(
                1.minutes.inWholeMilliseconds,
                (short?.events?.last() as EventPayload.AuthRequired).expiresAtMs,
            )
            assertEquals(
                10.minutes.inWholeMilliseconds,
                (long?.events?.last() as EventPayload.AuthRequired).expiresAtMs,
            )
        }

    @Test
    fun a_flow_whose_callback_port_stops_listening_closes() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))
            runCurrent()

            ports.stop("ses_a", CALLBACK_PORT)
            runCurrent()

            assertEquals<List<Pair<String, EventPayload>>>(
                listOf("ses_a" to EventPayload.AuthResolved(opened.id, AuthOutcome.CANCELLED)),
                emitted,
            )
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Closed, flows.claim(opened.id))
        }

    @Test
    fun a_session_that_ends_closes_its_flows_and_their_callbacks_get_closed() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            val closed = flows.closeSession("ses_a", AuthOutcome.CANCELLED)

            assertEquals(listOf(EventPayload.AuthResolved(opened.id, AuthOutcome.CANCELLED)), closed)
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Closed, flows.claim(opened.id))
        }

    @Test
    fun a_claimed_flow_is_used_once_and_then_already_used() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            assertIs<AuthFlows.Lookup.Found>(flows.claim(opened.id))
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.AlreadyUsed, flows.claim(opened.id))
            flows.finished(opened.id, AuthOutcome.COMPLETED)

            assertEquals<AuthFlows.Lookup>(
                AuthFlows.Lookup.AlreadyUsed,
                flows.claim(opened.id),
                "a replay after delivery is 409",
            )
            assertEquals<List<Pair<String, EventPayload>>>(
                listOf("ses_a" to EventPayload.AuthResolved(opened.id, AuthOutcome.COMPLETED)),
                emitted,
            )
        }

    @Test
    fun a_device_code_flow_cannot_be_claimed() =
        runTest {
            val flows = flows()
            val opened = assertNotNull(flows.openDeviceCode("ses_a", "GitHub", GITHUB, "WDJB-MJHT"))

            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Unknown, flows.claim(opened.id))
            assertEquals<AuthFlows.Lookup>(AuthFlows.Lookup.Unknown, flows.claim("auth_unknown"))
        }

    @Test
    fun a_failed_connection_reopens_the_flow_three_times_and_the_fourth_closes_it() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            repeat(3) {
                assertIs<AuthFlows.Lookup.Found>(flows.claim(opened.id))
                flows.connectFailed(opened.id)
            }
            assertIs<AuthFlows.Lookup.Found>(flows.claim(opened.id))
            flows.connectFailed(opened.id)

            assertEquals<List<Pair<String, EventPayload>>>(
                listOf("ses_a" to EventPayload.AuthResolved(opened.id, AuthOutcome.FAILED)),
                emitted,
            )
        }

    @Test
    fun of_many_concurrent_claims_on_one_flow_exactly_one_wins() {
        ports.listen("ses_a", CALLBACK_PORT)
        val flows = AuthFlows(ports = ports)
        val opened = assertIs<AuthFlows.Opened>(runBlocking { flows.openRedirect("ses_a", "example.com", signInUrl()) })

        val results =
            runBlocking {
                val workers = CoroutineScope(Dispatchers.Default)
                (1..64).map { workers.async { flows.claim(opened.id) } }.awaitAll()
            }

        assertEquals(1, results.count { it is AuthFlows.Lookup.Found })
        assertEquals(63, results.count { it == AuthFlows.Lookup.AlreadyUsed })
    }

    @Test
    fun nothing_a_flow_prints_shows_its_state() =
        runTest {
            ports.listen("ses_a", CALLBACK_PORT)
            val flows = flows()
            val opened = assertIs<AuthFlows.Opened>(flows.openRedirect("ses_a", "example.com", signInUrl()))

            val found = flows.inspect(opened.id)

            assertTrue("st-secret" !in found.toString())
            assertTrue("st-secret" !in (found as AuthFlows.Lookup.Found).callback.toString())
        }

    @Test
    fun a_restart_cancels_every_sign_in_the_log_shows_open() =
        runBlocking {
            EventLog.open(null, Dispatchers.IO.limitedParallelism(1)).use { log ->
                log.seed()
                val session = TEST_SESSION.id
                log.append(session, EventPayload.AuthRequired("auth_1", "GitHub", AuthKind.DEVICE_CODE, GITHUB))
                log.append(session, EventPayload.AuthRequired("auth_2", "example.com", AuthKind.REDIRECT, GITHUB))
                log.append(session, EventPayload.AuthResolved("auth_1", AuthOutcome.COMPLETED))
                assertEquals(listOf(session to "auth_2"), log.openSignIns())

                AuthFlows.endLeftovers(log::openSignIns) { id, payload -> log.append(id, payload) }

                assertEquals(
                    EventPayload.AuthResolved("auth_2", AuthOutcome.CANCELLED),
                    log.latest(session, 1).single().payload,
                )
                assertTrue(log.openSignIns().isEmpty())
            }
        }

    private fun signInUrl(
        port: Int = CALLBACK_PORT,
        state: String = "st-secret",
    ) = "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=$state" +
        "&redirect_uri=http%3A%2F%2Flocalhost%3A$port%2Fcallback"

    private companion object {
        const val CALLBACK_PORT = 8085
        const val BRIDGE_PORT = 8740
        const val DATABASE_PORT = 5432
        const val GITHUB = "https://github.com/login/device"
    }
}
