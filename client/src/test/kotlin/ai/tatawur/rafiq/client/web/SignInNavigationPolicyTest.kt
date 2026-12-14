package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.web.WebRequestKind.FRAME_NAVIGATION
import ai.tatawur.rafiq.client.web.WebRequestKind.NAVIGATION
import ai.tatawur.rafiq.client.web.WebRequestKind.PAGE_REQUEST
import ai.tatawur.rafiq.client.web.WebRequestKind.SUB_RESOURCE
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The sign-in browser's navigation rules from ADR 0015, one row per input. The attack numbers are those of
 * the ADR's "Attacks the implementation must withstand". Every blocking row has an allowed neighbour that
 * differs only in the thing the rule checks, so a rule that is too wide fails a row too.
 */
class SignInNavigationPolicyTest {
    private val policy = SignInNavigationPolicy(callbackPort = CALLBACK, bridgeOrigin = BRIDGE)

    @ParameterizedTest(name = "{0} as {1}")
    @MethodSource("rows")
    fun each_url_gets_the_decision_the_adr_states(
        url: String,
        kind: WebRequestKind,
        expected: WebDecision,
    ) {
        assertEquals(expected, policy.decide(url, kind))
    }

    @Test
    fun a_device_code_flow_intercepts_nothing() {
        val deviceCode = SignInNavigationPolicy(callbackPort = null, bridgeOrigin = BRIDGE)

        assertEquals(block(BlockReason.LOOPBACK), deviceCode.decide("http://localhost:$CALLBACK/cb", NAVIGATION))
        assertEquals(WebDecision.Load, deviceCode.decide("https://login.example.com/device", NAVIGATION))
    }

    @Test
    fun only_a_callback_with_the_sign_in_urls_path_and_state_is_intercepted() {
        val signInUrl =
            "https://login.example.com/authorize?client_id=weather-app&state=s1" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A$CALLBACK%2Fcallback"
        val match = assertNotNull(CallbackMatch.of(signInUrl))
        val strict = SignInNavigationPolicy(CALLBACK, BRIDGE, match)

        assertEquals(
            WebDecision.Intercept,
            strict.decide("http://localhost:$CALLBACK/callback?code=c&state=s1", NAVIGATION),
        )
        val mismatch = block(BlockReason.CALLBACK_MISMATCH)
        assertEquals(mismatch, strict.decide("http://localhost:$CALLBACK/callback?code=c&state=s2", NAVIGATION))
        assertEquals(mismatch, strict.decide("http://localhost:$CALLBACK/callback?code=c", NAVIGATION))
        assertEquals(mismatch, strict.decide("http://localhost:$CALLBACK/callback?state=s1&state=s2", NAVIGATION))
        assertEquals(mismatch, strict.decide("http://localhost:$CALLBACK/other?code=c&state=s1", NAVIGATION))
        assertEquals(mismatch, strict.decide("http://localhost:$CALLBACK/?code=c&state=s1", NAVIGATION))

        // No state in the sign-in URL: the path alone decides.
        val pathOnly = SignInNavigationPolicy(CALLBACK, BRIDGE, CallbackMatch.of(signInUrl.replace("&state=s1", "")))
        assertEquals(WebDecision.Intercept, pathOnly.decide("http://localhost:$CALLBACK/callback?code=c", NAVIGATION))
        assertEquals(mismatch, pathOnly.decide("http://localhost:$CALLBACK/elsewhere?code=c", NAVIGATION))

        // A sign-in URL that repeats state cannot say which one is meant, so it does not open.
        assertNull(CallbackMatch.of("$signInUrl&state=s2"))
    }

    // Zero padding past twelve digits once made a part unreadable as a number, so the host passed as a public
    // name. Browsers read these as the addresses they spell.
    @Test
    fun a_zero_padded_address_is_blocked_in_every_base() {
        val loopback = block(BlockReason.LOOPBACK)
        val private = block(BlockReason.PRIVATE_NETWORK)
        val rows =
            mapOf(
                "https://127.0.0.00000000000001/" to loopback,
                "https://0177.0.0.00000000000000001/" to loopback,
                "https://0x7f.0.0.0x00000000000001/" to loopback,
                "https://192.168.1.00000000000001/" to private,
                "https://0300.0250.01.000000000000001/" to private,
                "https://0xc0.0xa8.1.0x00000000000001/" to private,
                "https://100.64.0.00000000000001/" to private,
                "https://0144.0100.0.0000000000000001/" to private,
                "https://100.64.0.0x00000000000001/" to private,
                "https://1.2.3.99999999999999999999/" to private,
                "https://login.example.0x1/" to private,
            )
        for ((url, expected) in rows) assertEquals(expected, policy.decide(url, NAVIGATION), url)
    }

    companion object {
        private const val CALLBACK = 49152
        private const val OTHER = 49153
        private val BRIDGE = WebOrigin("https", "rafiq-server.example.ts.net", 443)

        private fun block(reason: BlockReason) = WebDecision.Block(reason)

        private fun row(
            url: String,
            kind: WebRequestKind,
            expected: WebDecision,
        ) = Arguments.of(url, kind, expected)

        @JvmStatic
        @Suppress("LongMethod") // A table; splitting it would hide the pairs of neighbours.
        fun rows(): List<Arguments> =
            listOf(
                // https anywhere, since sign-in chains through identity providers.
                row("https://login.example.com/authorize?client_id=weather-app", NAVIGATION, WebDecision.Load),
                row("https://id.example.org/sso", FRAME_NAVIGATION, WebDecision.Load),
                row("https://cdn.example.net/app.js", SUB_RESOURCE, WebDecision.Load),
                row("https://login.example.com/", PAGE_REQUEST, WebDecision.Load),
                // The callback: intercepted as a top-level navigation on exactly its port and a loopback literal.
                row("http://localhost:$CALLBACK/cb?code=placeholder&state=s", NAVIGATION, WebDecision.Intercept),
                row("http://127.0.0.1:$CALLBACK/cb?code=placeholder", NAVIGATION, WebDecision.Intercept),
                row("http://[::1]:$CALLBACK/cb?code=placeholder", NAVIGATION, WebDecision.Intercept),
                row("HTTP://LOCALHOST:$CALLBACK/cb", NAVIGATION, WebDecision.Intercept),
                // Attack 24: another loopback port, or the callback as a frame or a sub-resource. Blocked.
                row("http://localhost:$OTHER/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://127.0.0.1:$OTHER/", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://localhost/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://127.0.0.1:$CALLBACK/cb?code=placeholder", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("http://127.0.0.1:$CALLBACK/cb?code=placeholder", FRAME_NAVIGATION, block(BlockReason.LOOPBACK)),
                // A main-frame request the navigation callback did not see, such as a form POST. Not interceptable.
                row("http://localhost:$CALLBACK/cb", PAGE_REQUEST, block(BlockReason.LOOPBACK)),
                row("https://localhost:$OTHER/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://127.0.0.1/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::1]:8443/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://app.localhost/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("http://0.0.0.0:$OTHER/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::ffff:127.0.0.1]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                // Attack 5 on the phone: IPv4 spellings of loopback are loopback, and never the callback.
                row("http://2130706433:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://0x7f.0.0.1:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://127.1:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://017700000001:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("https://2130706433/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                // Attack 6: the callback over https is not the callback, it is a loopback probe.
                row("https://localhost:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                // Attack 3: names that resolve to loopback are not loopback literals. Cleartext, so blocked.
                row("http://127.0.0.1.nip.io:$CALLBACK/cb", NAVIGATION, block(BlockReason.CLEARTEXT)),
                row("http://localtest.me:$CALLBACK/cb", NAVIGATION, block(BlockReason.CLEARTEXT)),
                row("http://localhost.evil.test:$CALLBACK/cb", NAVIGATION, block(BlockReason.CLEARTEXT)),
                // Attack 7: a trailing dot is not the callback host.
                row("http://localhost.:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                // Attack 4: user info disguises the host. Blocked whichever side holds the loopback name.
                row("http://localhost@evil.test:$CALLBACK/cb", NAVIGATION, block(BlockReason.USER_INFO)),
                row("http://evil.test@localhost:$CALLBACK/cb", NAVIGATION, block(BlockReason.USER_INFO)),
                row("https://user@login.example.com/", NAVIGATION, block(BlockReason.USER_INFO)),
                // Attack 7: backslash and control characters do not parse.
                row("http://localhost:$CALLBACK\\@evil.test/cb", NAVIGATION, block(BlockReason.MALFORMED)),
                row("http://localhost:$CALLBACK/cb\r\nX: y", NAVIGATION, block(BlockReason.MALFORMED)),
                row("http://local%68ost:$CALLBACK/cb", NAVIGATION, block(BlockReason.MALFORMED)),
                row("http://localhost:99999/cb", NAVIGATION, block(BlockReason.MALFORMED)),
                // Plain http to any other host.
                row("http://login.example.com/authorize", NAVIGATION, block(BlockReason.CLEARTEXT)),
                row("http://cdn.example.net/app.js", SUB_RESOURCE, block(BlockReason.CLEARTEXT)),
                row("http://169.254.169.254/latest/meta-data/", NAVIGATION, block(BlockReason.CLEARTEXT)),
                // Attack 25 and 6: every other scheme.
                row("intent://scan/#Intent;scheme=zxing;end", NAVIGATION, block(BlockReason.SCHEME)),
                row("market://details?id=weather-app", NAVIGATION, block(BlockReason.SCHEME)),
                row("file:///etc/passwd", NAVIGATION, block(BlockReason.SCHEME)),
                row("content://settings/system", NAVIGATION, block(BlockReason.SCHEME)),
                row("javascript:alert(1)", NAVIGATION, block(BlockReason.SCHEME)),
                row("ftp://files.example.com/", NAVIGATION, block(BlockReason.SCHEME)),
                row("gopher://example.com/", NAVIGATION, block(BlockReason.SCHEME)),
                row("data:text/html,hello", NAVIGATION, block(BlockReason.SCHEME)),
                row("about:blank", NAVIGATION, block(BlockReason.SCHEME)),
                row("about:blank", FRAME_NAVIGATION, WebDecision.Load),
                // Attack 26: your server's origin, however the page reaches for it.
                row("https://rafiq-server.example.ts.net/sessions", SUB_RESOURCE, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://RAFIQ-SERVER.example.ts.net:443/sessions", NAVIGATION, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://rafiq-server.example.ts.net/", PAGE_REQUEST, block(BlockReason.BRIDGE_ORIGIN)),
                // M1: your server's host on any port, in any spelling of the host.
                row("https://rafiq-server.example.ts.net:8443/", SUB_RESOURCE, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://rafiq-server.example.ts.net./sessions", NAVIGATION, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://rafiq-server.example.ts.net../sessions", SUB_RESOURCE, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://RAFIQ-SERVER.example.ts.net./", PAGE_REQUEST, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://login.example.com.:8443/", NAVIGATION, WebDecision.Load),
                // M2: no private network host, however it is written. Public names are the neighbours above.
                row("https://10.0.0.1/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://192.168.1.1/admin", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://169.254.169.254/latest/meta-data/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://93.184.215.14/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://[fd00::1]/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://[::ffff:10.0.0.1]/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://router/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://printer.local/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://db.internal/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://nas.home.arpa/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://box.lan./", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://other-box.example.ts.net/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://example.com.1/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.corp/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.home/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.intranet/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.localdomain/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.private/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.test/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.example/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.invalid/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.onion/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.arpa/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://host.box/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://4.3.2.1.in-addr.arpa/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                // Public neighbours of the new suffixes: the suffix must be the whole last label.
                row("https://example.com/", NAVIGATION, WebDecision.Load),
                row("https://cdn.example.net/app.js", SUB_RESOURCE, WebDecision.Load),
                row("https://home.example.com/", NAVIGATION, WebDecision.Load),
                row("https://test.example.org/", NAVIGATION, WebDecision.Load),
                row("https://dropbox.com/", NAVIGATION, WebDecision.Load),
                // An IPv6 group is one to four hex digits, never a signed number.
                row("https://[::+1]/", SUB_RESOURCE, block(BlockReason.MALFORMED)),
                row("https://[::-1]/", SUB_RESOURCE, block(BlockReason.MALFORMED)),
                row("https://[::g]/", SUB_RESOURCE, block(BlockReason.MALFORMED)),
                row("https://ts.net.example.com/", NAVIGATION, WebDecision.Load),
                row("https://local.example.com/", NAVIGATION, WebDecision.Load),
                // M2 and L3: IPv4-mapped, compatible and padded IPv6 forms of loopback and of 0.0.0.0.
                row("https://[::ffff:0:0]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::ffff:7f00:1]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[0:0:0:0:0:ffff:127.0.0.1]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[0::1]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::01]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::127.0.0.1]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://[::]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                // L3: an internationalised spelling of localhost is localhost.
                row(
                    "https://\uFF4C\uFF4F\uFF43\uFF41\uFF4C\uFF48\uFF4F\uFF53\uFF54/",
                    NAVIGATION,
                    block(BlockReason.LOOPBACK),
                ),
                // The callback names the host as written: a padded or numeric spelling is not the callback.
                row("http://[0::1]:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://localhost.:$CALLBACK/cb", NAVIGATION, block(BlockReason.LOOPBACK)),
            )
    }
}
