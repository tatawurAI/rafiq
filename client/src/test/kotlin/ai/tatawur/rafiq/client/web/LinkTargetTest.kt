package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.web.LinkRefusal.AMBIGUOUS_SIGN_IN
import ai.tatawur.rafiq.client.web.LinkRefusal.BRIDGE
import ai.tatawur.rafiq.client.web.LinkRefusal.CLEARTEXT
import ai.tatawur.rafiq.client.web.LinkRefusal.LOOPBACK
import ai.tatawur.rafiq.client.web.LinkRefusal.MALFORMED
import ai.tatawur.rafiq.client.web.LinkRefusal.PREVIEW_PATH
import ai.tatawur.rafiq.client.web.LinkRefusal.PRIVATE_NETWORK
import ai.tatawur.rafiq.client.web.LinkRefusal.SCHEME
import ai.tatawur.rafiq.client.web.LinkRefusal.TOO_LONG
import ai.tatawur.rafiq.client.web.LinkRefusal.USER_INFO
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * ADR 0017, part 2: every link tapped in a session gets one of four answers. Refusing rows sit next to an
 * accepted neighbour that differs only in what the rule checks, so a rule that is too wide fails a row too.
 * "Attack n" is ADR 0017's list.
 */
class LinkTargetTest {
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rows")
    fun each_link_gets_the_answer_the_adr_states(
        link: String,
        expected: LinkTarget,
    ) {
        assertEquals(expected, classifyLink(link, BRIDGE_HOST))
    }

    @Test
    fun the_bridge_host_is_compared_in_its_canonical_form() {
        assertEquals(refused(BRIDGE), classifyLink("https://Weather.Example.COM./x", "weather.example.com"))
        assertEquals(page("https://weather.example.com/x"), classifyLink("https://weather.example.com/x", null))
    }

    @Test
    fun a_loopback_port_is_asked_of_the_bridge_even_when_the_bridge_is_paired_on_loopback() {
        // Only the port reaches your server, so a bridge reached through 127.0.0.1 does not hide the session's.
        assertEquals(LinkTarget.LoopbackPort(5173), classifyLink("http://127.0.0.1:5173/", "127.0.0.1"))
        assertEquals(refused(BRIDGE), classifyLink("https://127.0.0.1:8740/sessions", "127.0.0.1"))
    }

    @Test
    fun a_link_is_handed_on_with_a_lower_case_scheme_and_host() {
        // Android matches an intent's scheme case-sensitively: "HTTPS" finds no browser.
        assertEquals(page("https://example.com/A?B=C#D"), classifyLink("HTTPS://EXAMPLE.com/A?B=C#D", BRIDGE_HOST))
        assertEquals(page("https://example.com:8443/x"), classifyLink("Https://Example.COM.:8443/x", BRIDGE_HOST))
        val signIn = "HTTPS://Login.Example.com/a?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"
        assertEquals(
            LinkTarget.RedirectSignIn(
                "https://login.example.com/a?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb",
                8085,
            ),
            classifyLink(signIn, BRIDGE_HOST),
        )
    }

    @Test
    fun a_link_with_invisible_or_reordering_characters_is_refused() {
        for (char in listOf(
            '\u202e',
            '\u200b',
            '\u2066',
            '\u2028',
            '\u2029',
            '\u0085',
            '\ufeff',
            '\u00a0',
            '\u2003',
            '\u3000',
            '\ud800',
            '\udc00',
        )) {
            val link = "https://example.com/a${char}b"
            assertEquals(refused(MALFORMED), classifyLink(link, BRIDGE_HOST), "U+%04X".format(char.code))
        }
    }

    @Test
    fun a_link_longer_than_any_real_one_is_refused() {
        // The bridge's own cap on a sign-in URL, so a long OAuth URL with a claims parameter still opens.
        val path = "a".repeat(4096 - "https://example.com/".length)
        assertEquals(page("https://example.com/$path"), classifyLink("https://example.com/$path", BRIDGE_HOST))
        assertEquals(refused(TOO_LONG), classifyLink("https://example.com/${path}b", BRIDGE_HOST))
    }

    @Test
    fun nothing_that_holds_a_link_prints_it() {
        val url = "https://login.example.com/a?state=secret-state&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"
        val held =
            listOf(
                LinkTarget.PublicPage(url),
                LinkTarget.RedirectSignIn(url, 8085),
                LinkPrompt.Confirm(url, LinkTarget.RedirectSignIn(url, 8085)),
                LinkPrompt.Opening(url, LinkTarget.RedirectSignIn(url, 8085)),
                LinkPrompt.Refused(url, PRIVATE_NETWORK),
                LinkPrompt.NotOpened(url, LinkProblem.NoCard),
                LinkPrompt.CouldNotOpen(url),
                LinkOpen.OutsideBrowser(url),
                LinkTarget.LoopbackPort(5173, "/login.example.com?state=secret-state"),
                LinkPrompt.Confirm(url, LinkTarget.LoopbackPort(5173, "/x?state=secret-state")),
                LinkPrompt.Opening(url, LinkTarget.LoopbackPort(5173, "/x?state=secret-state")),
            )
        for (value in held) {
            val text = value.toString()
            assertFalse("secret-state" in text || "login.example.com" in text, text)
        }
    }

    companion object {
        private const val BRIDGE_HOST = "studio.example.com"
        private const val SIGN_IN = "https://login.example.com/oauth/authorize?client_id=cli&state=s1"

        private fun page(url: String) = LinkTarget.PublicPage(url)

        private fun port(
            port: Int,
            path: String = "/",
        ) = LinkTarget.LoopbackPort(port, path)

        private fun refused(reason: LinkRefusal) = LinkTarget.Refused(reason)

        private fun signIn(
            url: String,
            port: Int,
        ) = LinkTarget.RedirectSignIn(url, port)

        private fun row(
            link: String,
            expected: LinkTarget,
        ) = Arguments.of(link, expected)

        @JvmStatic
        fun rows(): List<Arguments> = publicPages() + loopbackPorts() + signIns() + refusals() + attacks()

        private fun publicPages() =
            listOf(
                row("https://example.com/docs?a=b#top", page("https://example.com/docs?a=b#top")),
                row("  https://example.com/a  ", page("https://example.com/a")),
                row("HTTPS://EXAMPLE.COM/A", page("https://example.com/A")),
                row("https://example.com:8443/", page("https://example.com:8443/")),
                row("https://docs.example.org/wiki/caf%C3%A9", page("https://docs.example.org/wiki/caf%C3%A9")),
                // A device-code page: no redirect_uri, so the phone's browser. The code shows in the Terminal.
                row("https://github.com/login/device", page("https://github.com/login/device")),
                // A redirect_uri that is not a loopback callback is an ordinary page to your phone.
                row(
                    "https://login.example.com/a?redirect_uri=https%3A%2F%2Fapp.example.com%2Fcb",
                    page("https://login.example.com/a?redirect_uri=https%3A%2F%2Fapp.example.com%2Fcb"),
                ),
                row(
                    "https://login.example.com/a?redirect_uri=https%3A%2F%2Flocalhost%3A8085%2Fcb",
                    page("https://login.example.com/a?redirect_uri=https%3A%2F%2Flocalhost%3A8085%2Fcb"),
                ),
                row(
                    "https://login.example.com/a?redirect_uri=http%3A%2F%2Flocalhost%2Fcb",
                    page("https://login.example.com/a?redirect_uri=http%3A%2F%2Flocalhost%2Fcb"),
                ),
                row(
                    "https://login.example.com/a?redirect_uri=http%3A%2F%2F2130706433%3A8085%2Fcb",
                    page("https://login.example.com/a?redirect_uri=http%3A%2F%2F2130706433%3A8085%2Fcb"),
                ),
                // The bridge's callback rule refuses a 0.0.0.0 redirect_uri, so the app does not start a sign-in.
                row(
                    "https://login.example.com/a?redirect_uri=http%3A%2F%2F0.0.0.0%3A8085%2Fcb",
                    page("https://login.example.com/a?redirect_uri=http%3A%2F%2F0.0.0.0%3A8085%2Fcb"),
                ),
            )

        private fun loopbackPorts() =
            listOf(
                row("http://localhost:5173", port(5173)),
                // The preview opens where the link points, less the fragment, which never reaches a server.
                row("http://localhost:5173/app?x=1#y", port(5173, "/app?x=1")),
                row("http://localhost:5173/a%20b?q=%2F", port(5173, "/a%20b?q=%2F")),
                row("http://localhost:3000/caf\u00e9", port(3000, "/caf%C3%A9")),
                row("http://localhost:5173?", port(5173)),
                row("http://localhost:5173/__rafiq", port(5173, "/__rafiq")),
                row("http://127.0.0.1:8000/", port(8000)),
                row("http://[::1]:3000/", port(3000)),
                row("HTTP://LOCALHOST:5173/", port(5173)),
                row("http://[::1]:80/", port(80)),
                // Dev servers print 0.0.0.0 for "every address". Only this spelling; see the LOOPBACK rows.
                row("http://0.0.0.0:8000/", port(8000)),
                row("http://localhost:65535", port(65535)),
            )

        private fun signIns() =
            listOf(
                row(
                    "$SIGN_IN&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback",
                    signIn("$SIGN_IN&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback", 8085),
                ),
                row(
                    "$SIGN_IN&redirect_uri=http%3A%2F%2F127.0.0.1%3A42719%2F",
                    signIn("$SIGN_IN&redirect_uri=http%3A%2F%2F127.0.0.1%3A42719%2F", 42719),
                ),
                row(
                    "$SIGN_IN&redirect_uri=http%3A%2F%2F%5B%3A%3A1%5D%3A9000%2Fcb",
                    signIn("$SIGN_IN&redirect_uri=http%3A%2F%2F%5B%3A%3A1%5D%3A9000%2Fcb", 9000),
                ),
                // Unescaped, as some tools print it.
                row(
                    "https://login.example.com/a?redirect_uri=http://localhost:8085/cb",
                    signIn("https://login.example.com/a?redirect_uri=http://localhost:8085/cb", 8085),
                ),
            )

        private fun refusals() =
            listOf(
                row("", refused(MALFORMED)),
                row("https:///no-host", refused(MALFORMED)),
                row("https://example.com/\u001b[31m", refused(MALFORMED)),
                row("https://example.com/a b", refused(MALFORMED)),
                row("https://exa\\mple.com/", refused(MALFORMED)),
                row("not a link", refused(MALFORMED)),
                // A look-alike name outside ASCII: the Cyrillic "е" in "еxample".
                row("https://еxample.com/", refused(MALFORMED)),
                row("http://%6c%6fcalhost:5173/", refused(MALFORMED)),
                row("javascript:alert(1)", refused(SCHEME)),
                row("file:///etc/passwd", refused(SCHEME)),
                row("intent://scan#Intent;scheme=zxing;end", refused(SCHEME)),
                row("ssh://example.com", refused(SCHEME)),
                row("ftp://example.com/file", refused(SCHEME)),
                row("mailto:someone@example.com", refused(SCHEME)),
                row("https://user:secret@example.com", refused(USER_INFO)),
                row("https://example.com@evil.example.net/", refused(USER_INFO)),
                row("http://user@localhost:5173/", refused(USER_INFO)),
                row("http://example.com/", refused(CLEARTEXT)),
                // Loopback, but not as one of the three plain spellings with a port.
                row("http://localhost/", refused(LOOPBACK)),
                row("http://localhost:0/", refused(LOOPBACK)),
                row("https://localhost:5173/", refused(LOOPBACK)),
                row("https://127.0.0.1:5173/", refused(LOOPBACK)),
                row("http://localhost.:5173/", refused(LOOPBACK)),
                row("http://LOCALHOST..:5173/", refused(LOOPBACK)),
                row("http://app.localhost:5173/", refused(LOOPBACK)),
                row("http://127.0.0.2:5173/", refused(LOOPBACK)),
                row("http://127.1:5173/", refused(LOOPBACK)),
                row("http://2130706433:5173/", refused(LOOPBACK)),
                row("http://0x7f.1:5173/", refused(LOOPBACK)),
                row("http://017700000001:5173/", refused(LOOPBACK)),
                row("http://0.0.0.0.:8000/", refused(LOOPBACK)),
                row("http://0.0.0.0/", refused(LOOPBACK)),
                // A port on your server, but a path the preview would refuse: its own routes, another origin, or
                // more than your server reads.
                row("http://localhost:5173/__rafiq/enter?ticket=t", refused(PREVIEW_PATH)),
                row("http://localhost:5173//evil.example.net/", refused(PREVIEW_PATH)),
                row("http://localhost:5173/a/../__rafiq/enter", refused(PREVIEW_PATH)),
                row("http://localhost:5173/${"a".repeat(2048)}", refused(PREVIEW_PATH)),
                row("http://0:8000/", refused(LOOPBACK)),
                row("https://0.0.0.0:8000/", refused(LOOPBACK)),
                row("http://[0:0::1]:5173/", refused(LOOPBACK)),
                row("http://[::ffff:127.0.0.1]:5173/", refused(LOOPBACK)),
                // A sign-in that the bridge's single-redirect, single-state rule would refuse.
                row(
                    "$SIGN_IN&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2F&redirect_uri=https%3A%2F%2Fa.example.com",
                    refused(AMBIGUOUS_SIGN_IN),
                ),
                row(
                    "$SIGN_IN&state=s2&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2F",
                    refused(AMBIGUOUS_SIGN_IN),
                ),
                row("https://login.example.com/a?redirect_uri=%E0%A4%A", refused(MALFORMED)),
            )

        // ADR 0017, attack 3: a host on your tailnet or LAN is never opened, in any spelling.
        private fun attacks() =
            listOf(
                row("https://studio.tail1234.ts.net/", refused(PRIVATE_NETWORK)),
                row("https://STUDIO.tail1234.TS.NET./", refused(PRIVATE_NETWORK)),
                row("http://studio.tail1234.ts.net:8080/", refused(PRIVATE_NETWORK)),
                row("http://router.lan/", refused(PRIVATE_NETWORK)),
                row("https://nas.local/", refused(PRIVATE_NETWORK)),
                row("https://printer/", refused(PRIVATE_NETWORK)),
                row("http://192.168.1.1/", refused(PRIVATE_NETWORK)),
                row("https://10.0.0.5:8443/", refused(PRIVATE_NETWORK)),
                row("https://172.16.0.1/", refused(PRIVATE_NETWORK)),
                row("http://100.101.102.103:5173/", refused(PRIVATE_NETWORK)),
                row("https://0xc0a80101/", refused(PRIVATE_NETWORK)),
                row("https://3232235777/", refused(PRIVATE_NETWORK)),
                row("https://8.8.8.8/", refused(PRIVATE_NETWORK)),
                row("https://[fd7a:115c:a1e0::1]/", refused(PRIVATE_NETWORK)),
                row("https://[2001:db8::1]:8443/", refused(PRIVATE_NETWORK)),
                row("https://studio.beta.tailscale.net/", refused(PRIVATE_NETWORK)),
                // Zero padding past twelve digits, in decimal, octal and hex: loopback, private and CGNAT.
                row("https://127.0.0.00000000000001/", refused(LOOPBACK)),
                row("https://0177.0.0.00000000000000001/", refused(LOOPBACK)),
                row("https://0x7f.0.0.0x00000000000001/", refused(LOOPBACK)),
                row("http://127.0.0.00000000000001:5173/", refused(LOOPBACK)),
                row("https://192.168.1.00000000000001/", refused(PRIVATE_NETWORK)),
                row("https://0300.0250.01.000000000000001/", refused(PRIVATE_NETWORK)),
                row("https://0xc0.0xa8.1.0x00000000000001/", refused(PRIVATE_NETWORK)),
                row("https://100.64.0.00000000000001/", refused(PRIVATE_NETWORK)),
                row("https://0144.0100.0.0000000000000001/", refused(PRIVATE_NETWORK)),
                row("https://100.64.0.0x00000000000001/", refused(PRIVATE_NETWORK)),
                // A numeric last label is never a public name, even when it is too large to be an address.
                row("https://1.2.3.99999999999999999999/", refused(PRIVATE_NETWORK)),
                row("https://login.example.0x1/", refused(PRIVATE_NETWORK)),
                row("https://login.example.0xfffffffffffffffffffff/", refused(PRIVATE_NETWORK)),
                // A sign-in whose page itself is on your network is refused before its redirect is read.
                row(
                    "https://idp.corp/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2F",
                    refused(PRIVATE_NETWORK),
                ),
                // The bridge's own host, on any port and scheme.
                row("https://$BRIDGE_HOST/sessions", refused(BRIDGE)),
                row("https://$BRIDGE_HOST:8443/", refused(BRIDGE)),
                row("http://$BRIDGE_HOST:8740/", refused(BRIDGE)),
            )
    }
}
