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
 * The preview browser's navigation rules from ADR 0015, one row per input, with the ADR's attack numbers.
 * As in [SignInNavigationPolicyTest], each blocking row has an allowed neighbour.
 */
class PreviewNavigationPolicyTest {
    private val policy = PreviewNavigationPolicy(PREVIEW, BRIDGE)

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
    fun the_ticketed_url_must_be_https_on_the_announced_origin() {
        val announced = "https://$HOST:8443/"

        val ok = PreviewNavigationPolicy.forTicket(announced, "https://$HOST:8443/__rafiq/enter?ticket=t", BRIDGE)
        assertNotNull(ok)
        assertEquals(PREVIEW, ok.previewOrigin)

        // Another slot, your server's own origin, another host, cleartext, user info, or not a URL at all.
        assertNull(PreviewNavigationPolicy.forTicket(announced, "https://$HOST:10000/__rafiq/enter?ticket=t", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket(announced, "https://$HOST/__rafiq/enter?ticket=t", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket(announced, "https://evil.test:8443/__rafiq/enter", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket(announced, "http://$HOST:8443/__rafiq/enter", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket(announced, "https://x@$HOST:8443/__rafiq/enter", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket(announced, "not a url", BRIDGE))
        assertNull(PreviewNavigationPolicy.forTicket("https://$HOST/", "https://$HOST/__rafiq/enter", BRIDGE))
    }

    @Test
    fun the_bridge_host_is_blocked_on_every_port_and_the_preview_origin_still_loads() {
        // A preview on a host of its own, so only the bridge-host rule can block the bridge's other ports.
        val bridge = WebOrigin("https", "rafiq-server.example.com", 443)
        val ownHost = PreviewNavigationPolicy(WebOrigin("https", "preview.example.com", 443), bridge)

        assertEquals(WebDecision.Load, ownHost.decide("https://preview.example.com/", NAVIGATION))
        assertEquals(WebDecision.Load, ownHost.decide("https://cdn.example.net/app.js", SUB_RESOURCE))
        val blocked = block(BlockReason.BRIDGE_ORIGIN)
        assertEquals(blocked, ownHost.decide("https://rafiq-server.example.com:8443/sessions", SUB_RESOURCE))
        assertEquals(blocked, ownHost.decide("https://rafiq-server.example.com:9000/", NAVIGATION))
        assertEquals(blocked, ownHost.decide("https://rafiq-server.example.com/sessions", SUB_RESOURCE))

        // The preview's own origin is checked first, even when it shares the bridge's host.
        val sameHost = PreviewNavigationPolicy(WebOrigin("https", "rafiq-server.example.com", 8443), bridge)
        assertEquals(WebDecision.Load, sameHost.decide("https://rafiq-server.example.com:8443/", PAGE_REQUEST))
    }

    companion object {
        private const val HOST = "rafiq-server.example.ts.net"
        private val PREVIEW = WebOrigin("https", HOST, 8443)
        private val BRIDGE = WebOrigin("https", HOST, 443)

        private fun block(reason: BlockReason) = WebDecision.Block(reason)

        private fun row(
            url: String,
            kind: WebRequestKind,
            expected: WebDecision,
        ) = Arguments.of(url, kind, expected)

        @JvmStatic
        fun rows(): List<Arguments> =
            listOf(
                // The preview's own origin, in any form of request.
                row("https://$HOST:8443/__rafiq/enter?ticket=t", NAVIGATION, WebDecision.Load),
                row("https://$HOST:8443/", PAGE_REQUEST, WebDecision.Load),
                row("https://$HOST:8443/@vite/client", SUB_RESOURCE, WebDecision.Load),
                row("https://$HOST:8443/embed", FRAME_NAVIGATION, WebDecision.Load),
                row("about:srcdoc", FRAME_NAVIGATION, WebDecision.Load),
                // Attack 26: your server's origin from inside the preview.
                row("https://$HOST/sessions", SUB_RESOURCE, block(BlockReason.BRIDGE_ORIGIN)),
                row("https://$HOST:443/sessions", NAVIGATION, block(BlockReason.BRIDGE_ORIGIN)),
                // Attack 32 and "previews of previews": another slot on the same host.
                row("https://$HOST:10000/", NAVIGATION, block(BlockReason.OTHER_PREVIEW)),
                row("https://$HOST:10000/api", SUB_RESOURCE, block(BlockReason.OTHER_PREVIEW)),
                // Attack 34: the dev server's own loopback address, and any other on your phone.
                row("http://localhost:5173/login", NAVIGATION, block(BlockReason.LOOPBACK)),
                row("http://127.0.0.1:5173/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://localhost:5173/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("ws://localhost:5173/", SUB_RESOURCE, block(BlockReason.SCHEME)),
                // Another site: offered outside as a top-level https page, never loaded as the page here.
                row("https://docs.example.com/guide", NAVIGATION, WebDecision.OfferOutside),
                row("https://docs.example.com/guide", PAGE_REQUEST, block(BlockReason.OTHER_ORIGIN)),
                row("https://video.example.com/embed", FRAME_NAVIGATION, block(BlockReason.OTHER_ORIGIN)),
                row("https://fonts.example.net/inter.woff2", SUB_RESOURCE, WebDecision.Load),
                row("http://docs.example.com/guide", NAVIGATION, block(BlockReason.CLEARTEXT)),
                row("http://cdn.example.net/lib.js", SUB_RESOURCE, block(BlockReason.CLEARTEXT)),
                // The preview on cleartext is not the preview.
                row("http://$HOST:8443/", NAVIGATION, block(BlockReason.OTHER_PREVIEW)),
                // Attack 25: other schemes and user info.
                row("intent://open#Intent;end", NAVIGATION, block(BlockReason.SCHEME)),
                row("file:///sdcard/notes.txt", NAVIGATION, block(BlockReason.SCHEME)),
                row("javascript:alert(1)", NAVIGATION, block(BlockReason.SCHEME)),
                row("https://user@$HOST:8443/", NAVIGATION, block(BlockReason.USER_INFO)),
                row("https://$HOST:8443/a\\b", NAVIGATION, block(BlockReason.MALFORMED)),
                // M1: the host with trailing dots is the same host.
                row("https://$HOST.:8443/", PAGE_REQUEST, WebDecision.Load),
                row("https://$HOST.:10000/", NAVIGATION, block(BlockReason.OTHER_PREVIEW)),
                row("https://$HOST..:10000/api", SUB_RESOURCE, block(BlockReason.OTHER_PREVIEW)),
                row("https://${HOST.uppercase()}.:443/", SUB_RESOURCE, block(BlockReason.BRIDGE_ORIGIN)),
                // M2: only the preview's own origin may be private. Public https sub-resources still load.
                row("https://other-box.example.ts.net/api", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://other-box.example.ts.net/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://10.0.0.5/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://192.168.1.1/", NAVIGATION, block(BlockReason.PRIVATE_NETWORK)),
                row("https://printer.local/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://intranet/", SUB_RESOURCE, block(BlockReason.PRIVATE_NETWORK)),
                row("https://[::ffff:0:0]/", SUB_RESOURCE, block(BlockReason.LOOPBACK)),
                row("https://cdn.example.net/lib.js", SUB_RESOURCE, WebDecision.Load),
            )
    }
}
