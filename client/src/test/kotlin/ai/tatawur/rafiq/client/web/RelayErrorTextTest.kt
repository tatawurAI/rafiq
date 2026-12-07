package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every error code of the relay and preview routes gets its own reason, and so its own sentence on screen. A code
 * that fell into the catch-all would show a vague "refused" where the screen can say what to do.
 */
class RelayErrorTextTest {
    @Test
    fun each_callback_error_code_maps_to_its_own_reason() {
        val expected =
            mapOf(
                AuthRelayErrorCodes.INVALID_CALLBACK_URL to SignInFailure.INVALID_CALLBACK,
                AuthRelayErrorCodes.PAYLOAD_TOO_LARGE to SignInFailure.INVALID_CALLBACK,
                AuthRelayErrorCodes.CALLBACK_TARGET_REFUSED to SignInFailure.TARGET_REFUSED,
                AuthRelayErrorCodes.UNKNOWN_AUTH to SignInFailure.UNKNOWN,
                AuthRelayErrorCodes.AUTH_ALREADY_USED to SignInFailure.ALREADY_USED,
                AuthRelayErrorCodes.AUTH_EXPIRED to SignInFailure.EXPIRED,
                AuthRelayErrorCodes.TOO_MANY_ATTEMPTS to SignInFailure.TOO_MANY,
                AuthRelayErrorCodes.CALLBACK_UNREACHABLE to SignInFailure.UNREACHABLE,
                "a_code_from_a_newer_server" to SignInFailure.REFUSED,
            )

        assertEquals(expected, expected.mapValues { (code, _) -> signInFailureFor(CommandResult.Failed(code, "x")) })
        assertEquals(SignInFailure.UNKNOWN, signInFailureFor(CommandResult.NotFound))
        assertEquals(SignInFailure.TOO_MANY, signInFailureFor(CommandResult.RateLimited(null)))
        assertEquals(SignInFailure.OFFLINE, signInFailureFor(CommandResult.Offline))
    }

    @Test
    fun each_preview_error_code_maps_to_its_own_reason() {
        val expected =
            mapOf(
                PreviewErrorCodes.UNKNOWN_PREVIEW to PreviewClosed.UNKNOWN,
                PreviewErrorCodes.PREVIEW_ENDED to PreviewClosed.ENDED,
                PreviewErrorCodes.TOO_MANY_ATTEMPTS to PreviewClosed.TOO_MANY,
                "a_code_from_a_newer_server" to PreviewClosed.FAILED,
            )

        assertEquals(expected, expected.mapValues { (code, _) -> previewClosedFor(CommandResult.Failed(code, "x")) })
        assertEquals(PreviewClosed.UNKNOWN, previewClosedFor(CommandResult.NotFound))
        assertEquals(PreviewClosed.OFFLINE, previewClosedFor(CommandResult.Offline))
    }
}
