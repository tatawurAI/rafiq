package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.AuthCallbackRequest
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewOpenRequest
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The sign-in relay and preview bodies: their wire shape, and that the ones holding a credential never print it. */
class RelayWireTest {
    @Test
    fun a_callback_request_and_its_answer_have_the_documented_wire_shape() {
        val request = AuthCallbackRequest("http://localhost:53682/callback?code=placeholder-code&state=s1")
        val answer = AuthCallbackResponse(delivered = true, upstreamStatus = 200)

        val requestJson = protocolJson.encodeToString(AuthCallbackRequest.serializer(), request)
        val answerJson = protocolJson.encodeToString(AuthCallbackResponse.serializer(), answer)

        assertEquals("""{"url":"http://localhost:53682/callback?code=placeholder-code&state=s1"}""", requestJson)
        assertEquals("""{"delivered":true,"upstream_status":200}""", answerJson)
        assertEquals(request, protocolJson.decodeFromString(AuthCallbackRequest.serializer(), requestJson))
        assertEquals(answer, protocolJson.decodeFromString(AuthCallbackResponse.serializer(), answerJson))
    }

    @Test
    fun an_answer_without_a_status_and_with_fields_from_a_newer_bridge_decodes() {
        val answer =
            protocolJson.decodeFromString(AuthCallbackResponse.serializer(), """{"delivered":false,"took_ms":12}""")

        assertEquals(AuthCallbackResponse(delivered = false, upstreamStatus = null), answer)
    }

    @Test
    fun a_preview_open_answer_has_the_documented_wire_shape() {
        val answer =
            PreviewOpenResponse(
                url = "https://server.example.ts.net:8443/__rafiq/enter?ticket=placeholder-ticket",
                expiresAtMs = 1_767_225_660_000,
            )

        val json = protocolJson.encodeToString(PreviewOpenResponse.serializer(), answer)

        assertEquals(
            """{"url":"https://server.example.ts.net:8443/__rafiq/enter?ticket=placeholder-ticket",""" +
                """"expires_at_ms":1767225660000}""",
            json,
        )
        assertEquals(answer, protocolJson.decodeFromString(PreviewOpenResponse.serializer(), json))
    }

    @Test
    fun a_preview_open_request_has_the_documented_wire_shape_and_an_empty_one_means_the_root() {
        val request = PreviewOpenRequest(path = "/api/health?full=1")

        val json = protocolJson.encodeToString(PreviewOpenRequest.serializer(), request)

        assertEquals("""{"path":"/api/health?full=1"}""", json)
        assertEquals(request, protocolJson.decodeFromString(PreviewOpenRequest.serializer(), json))
        assertEquals(
            PreviewOpenRequest(path = null),
            protocolJson.decodeFromString(PreviewOpenRequest.serializer(), "{}"),
        )
        assertEquals("{}", protocolJson.encodeToString(PreviewOpenRequest.serializer(), PreviewOpenRequest()))
    }

    @Test
    fun bodies_that_hold_a_code_or_a_ticket_never_print_it() {
        val request = AuthCallbackRequest("http://localhost:53682/callback?code=placeholder-code")
        val answer = PreviewOpenResponse("https://server.example.ts.net:8443/__rafiq/enter?ticket=t-1", 0)
        val open = PreviewOpenRequest("/dashboard?token=placeholder-token")

        assertFalse("placeholder-code" in request.toString())
        assertFalse("t-1" in answer.toString())
        assertFalse("placeholder-token" in open.toString())
    }

    // The app branches on these strings, so they are pinned like any other wire name.
    @Test
    fun error_codes_have_their_documented_wire_names() {
        assertEquals(
            listOf(
                "invalid_callback_url",
                "callback_target_refused",
                "unknown_auth",
                "auth_already_used",
                "auth_expired",
                "payload_too_large",
                "too_many_attempts",
                "callback_unreachable",
            ),
            listOf(
                AuthRelayErrorCodes.INVALID_CALLBACK_URL,
                AuthRelayErrorCodes.CALLBACK_TARGET_REFUSED,
                AuthRelayErrorCodes.UNKNOWN_AUTH,
                AuthRelayErrorCodes.AUTH_ALREADY_USED,
                AuthRelayErrorCodes.AUTH_EXPIRED,
                AuthRelayErrorCodes.PAYLOAD_TOO_LARGE,
                AuthRelayErrorCodes.TOO_MANY_ATTEMPTS,
                AuthRelayErrorCodes.CALLBACK_UNREACHABLE,
            ),
        )
        assertEquals(
            listOf("unknown_preview", "preview_ended", "too_many_attempts", "invalid_preview_path"),
            listOf(
                PreviewErrorCodes.UNKNOWN_PREVIEW,
                PreviewErrorCodes.PREVIEW_ENDED,
                PreviewErrorCodes.TOO_MANY_ATTEMPTS,
                PreviewErrorCodes.INVALID_PREVIEW_PATH,
            ),
        )
    }
}
