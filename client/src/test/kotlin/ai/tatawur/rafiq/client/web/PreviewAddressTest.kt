package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.web.LinkRefusal.BRIDGE
import ai.tatawur.rafiq.client.web.LinkRefusal.CLEARTEXT
import ai.tatawur.rafiq.client.web.LinkRefusal.LOOPBACK
import ai.tatawur.rafiq.client.web.LinkRefusal.MALFORMED
import ai.tatawur.rafiq.client.web.LinkRefusal.PREVIEW_PATH
import ai.tatawur.rafiq.client.web.LinkRefusal.PRIVATE_NETWORK
import ai.tatawur.rafiq.client.web.LinkRefusal.SCHEME
import ai.tatawur.rafiq.client.web.LinkRefusal.USER_INFO
import ai.tatawur.rafiq.protocol.api.PreviewPath
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The Previews sheet's address bar takes what people type, which is looser than a link, and still opens no more
 * than the same link tapped in a session. Refusing rows sit next to an accepted neighbour that differs only in
 * what the rule checks.
 */
class PreviewAddressTest {
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rows")
    fun each_typed_address_gets_the_answer_a_tapped_link_would(
        typed: String,
        expected: PreviewAddress,
    ) {
        assertEquals(expected, parsePreviewAddress(typed, BRIDGE_HOST))
    }

    @Test
    fun the_longest_path_your_server_reads_opens_and_one_more_character_does_not() {
        val longest = "/" + "a".repeat(PreviewPath.MAX_CHARS - 1)
        assertEquals(port(5174, longest), parsePreviewAddress("5174$longest", BRIDGE_HOST))
        assertEquals(refused(PREVIEW_PATH), parsePreviewAddress("5174${longest}a", BRIDGE_HOST))
        assertEquals(refused(PREVIEW_PATH), parsePreviewAddress("5174/?${"q".repeat(PreviewPath.MAX_CHARS)}", null))
    }

    @Test
    fun a_typed_link_is_never_printed() {
        val typed = parsePreviewAddress("https://login.example.com/a?state=secret-state", BRIDGE_HOST)
        assertEquals(link("https://login.example.com/a?state=secret-state"), typed)
        assertFalse("secret-state" in typed.toString())
        val typedPort = parsePreviewAddress("5174/admin?token=secret-token", BRIDGE_HOST)
        assertEquals(port(5174, "/admin?token=secret-token"), typedPort)
        assertFalse("secret-token" in typedPort.toString() || "admin" in typedPort.toString(), typedPort.toString())
    }

    companion object {
        private const val BRIDGE_HOST = "studio.example.com"

        private fun port(
            port: Int,
            path: String = "/",
        ) = PreviewAddress.Port(port, path)

        private fun link(url: String) = PreviewAddress.Link(url)

        private fun refused(reason: LinkRefusal) = PreviewAddress.Refused(reason)

        private fun row(
            typed: String,
            expected: PreviewAddress,
        ) = Arguments.of(typed, expected)

        @JvmStatic
        fun rows(): List<Arguments> = ports() + links() + refusals()

        private fun ports() =
            listOf(
                row("5174", port(5174)),
                row(" 5174 ", port(5174)),
                row("5174/docs", port(5174, "/docs")),
                row("5174/v1.2/...x/app.js?next=../", port(5174, "/v1.2/...x/app.js?next=../")),
                row("5174?tab=2", port(5174, "/?tab=2")),
                row("5174#top", port(5174)),
                row("localhost:5174/settings", port(5174, "/settings")),
                row("LocalHost:5174/Settings", port(5174, "/Settings")),
                row("127.0.0.1:5174", port(5174)),
                row("[::1]:5174", port(5174)),
                row("0.0.0.0:5174", port(5174)),
                row("http://localhost:5174/x?y=1", port(5174, "/x?y=1")),
                row("http://localhost:5174/x?y=1#frag", port(5174, "/x?y=1")),
                row("HTTP://127.0.0.1:8000/api/health", port(8000, "/api/health")),
            )

        private fun links() =
            listOf(
                row("https://example.com/docs", link("https://example.com/docs")),
                // No scheme in front of a public name reads as https, as a browser's address bar does.
                row("example.com/docs", link("https://example.com/docs")),
                row("docs.example.org:8443", link("https://docs.example.org:8443")),
                // A sign-in typed in goes to the same opener as one tapped, which starts it on your server.
                row(
                    "https://login.example.com/a?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb",
                    link("https://login.example.com/a?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"),
                ),
            )

        private fun refusals() =
            listOf(
                row("", refused(MALFORMED)),
                row("   ", refused(MALFORMED)),
                row("not an address", refused(MALFORMED)),
                row("99999", refused(MALFORMED)),
                row("0", refused(LOOPBACK)),
                row("localhost", refused(LOOPBACK)),
                row("localhost:5174.", refused(MALFORMED)),
                row("https://localhost:5174/", refused(LOOPBACK)),
                row("127.0.0.2:5174", refused(LOOPBACK)),
                row("app.localhost:5174", refused(LOOPBACK)),
                row("5174/__rafiq/enter?ticket=t", refused(PREVIEW_PATH)),
                row("localhost:5174//evil.example.net", refused(PREVIEW_PATH)),
                // Outside ASCII is sent as a browser would, UTF-8 percent-encoded.
                row("5174/caf\u00e9?q=\u00fc", port(5174, "/caf%C3%A9?q=%C3%BC")),
                row("5174/\ud83d\ude00", port(5174, "/%F0%9F%98%80")),
                // A dot segment resolves elsewhere in the browser, possibly under /__rafiq/. Dots in a name are fine.
                row("5174/a/../__rafiq/enter", refused(PREVIEW_PATH)),
                row("5174/./docs", refused(PREVIEW_PATH)),
                row("5174/%2E%2e/docs", refused(PREVIEW_PATH)),
                row("5174/docs/..", refused(PREVIEW_PATH)),
                row("5174/a\\b", refused(MALFORMED)),
                row("5174/a b", refused(MALFORMED)),
                row("user@localhost:5174", refused(USER_INFO)),
                row("http://example.com/", refused(CLEARTEXT)),
                row("studio.example.com/sessions", refused(BRIDGE)),
                row("nas.local:5000", refused(PRIVATE_NETWORK)),
                row("studio.tail1234.ts.net:8443", refused(PRIVATE_NETWORK)),
                row("192.168.1.10:5174", refused(PRIVATE_NETWORK)),
                row("javascript:alert(1)", refused(SCHEME)),
                row("file:///etc/passwd", refused(SCHEME)),
                row("ftp://localhost:5174/", refused(SCHEME)),
            )
    }
}
