package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.protocol.api.SignInRefusedError
import ai.tatawur.rafiq.protocol.api.SignInRequest
import ai.tatawur.rafiq.protocol.api.SignInStartResponse
import ai.tatawur.rafiq.protocol.api.SlotsBusyError
import kotlinx.serialization.KSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The bodies of the on-demand preview and tapped sign-in routes (ADR 0017): wire shape, and what never prints. */
class OnDemandWireTest {
    private fun <T> roundTrip(
        serializer: KSerializer<T>,
        value: T,
        json: String,
    ) {
        assertEquals(json, protocolJson.encodeToString(serializer, value))
        assertEquals(value, protocolJson.decodeFromString(serializer, json))
    }

    @Test
    fun a_port_preview_and_a_busy_answer_have_the_documented_wire_shape() {
        roundTrip(
            PortPreviewResponse.serializer(),
            PortPreviewResponse("pv_1", "https://server.example.ts.net:8443", "node on port 5173", 5173),
            """{"id":"pv_1","url":"https://server.example.ts.net:8443","label":"node on port 5173","port":5173}""",
        )
        roundTrip(
            SlotsBusyError.serializer(),
            SlotsBusyError(
                ApiErrorDetail(PreviewErrorCodes.SLOTS_BUSY, "Every preview slot is in use."),
                listOf(BusyPreview("pv_2", "ses_docs_site", 3000, "node on port 3000", 1_767_225_600_000)),
            ),
            """{"error":{"code":"slots_busy","message":"Every preview slot is in use."},"previews":[{"id":"pv_2",""" +
                """"session_id":"ses_docs_site","port":3000,"label":"node on port 3000",""" +
                """"last_used_at_ms":1767225600000}]}""",
        )
    }

    // Older clients read every error body as ApiError, so the extra fields must not hide the code.
    @Test
    fun the_busy_and_refused_bodies_still_read_as_a_plain_error() {
        val busy = """{"error":{"code":"slots_busy","message":"Busy."},"previews":[]}"""
        val refused = """{"error":{"code":"sign_in_refused","message":"No."},"refusal":"port_not_in_session"}"""

        assertEquals("slots_busy", protocolJson.decodeFromString(ApiError.serializer(), busy).error.code)
        assertEquals("sign_in_refused", protocolJson.decodeFromString(ApiError.serializer(), refused).error.code)
    }

    @Test
    fun a_sign_in_request_its_answer_and_its_refusal_have_the_documented_wire_shape() {
        roundTrip(
            SignInRequest.serializer(),
            SignInRequest("https://login.example.com/authorize?redirect_uri=http://localhost:53682/cb&state=s1"),
            """{"url":"https://login.example.com/authorize?redirect_uri=http://localhost:53682/cb&state=s1"}""",
        )
        roundTrip(SignInStartResponse.serializer(), SignInStartResponse("au_1"), """{"auth_id":"au_1"}""")
        roundTrip(
            SignInRefusedError.serializer(),
            SignInRefusedError(
                ApiErrorDetail(AuthRelayErrorCodes.SIGN_IN_REFUSED, "No."),
                SignInRefusal.PORT_NOT_LISTENING,
            ),
            """{"error":{"code":"sign_in_refused","message":"No."},"refusal":"port_not_listening"}""",
        )
    }

    @Test
    fun a_refusal_reason_from_a_newer_bridge_reads_as_unknown() {
        val newer = """{"error":{"code":"sign_in_refused","message":"No."},"refusal":"provider_blocked"}"""

        assertEquals(
            SignInRefusal.UNKNOWN,
            protocolJson.decodeFromString(SignInRefusedError.serializer(), newer).refusal,
        )
    }

    // The app branches on these strings, so they are pinned like any other wire name.
    @Test
    fun refusal_reasons_and_error_codes_have_their_documented_wire_names() {
        assertEquals(
            listOf(
                "relay_off",
                "ports_unknown",
                "not_a_redirect_sign_in",
                "port_reserved",
                "port_not_listening",
                "port_not_in_session",
                "unknown",
            ),
            SignInRefusal.entries.map { protocolJson.encodeToString(SignInRefusal.serializer(), it).trim('"') },
        )
        assertEquals(
            listOf("port_not_eligible", "slots_busy", "sign_in_refused"),
            listOf(
                PreviewErrorCodes.PORT_NOT_ELIGIBLE,
                PreviewErrorCodes.SLOTS_BUSY,
                AuthRelayErrorCodes.SIGN_IN_REFUSED,
            ),
        )
    }

    @Test
    fun a_sign_in_request_never_prints_its_url() {
        val request = SignInRequest("https://login.example.com/authorize?state=placeholder-state")

        assertFalse("placeholder-state" in request.toString())
        assertFalse("login.example.com" in request.toString())
    }
}
