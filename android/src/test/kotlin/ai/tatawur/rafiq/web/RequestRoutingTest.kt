package ai.tatawur.rafiq.web

import ai.tatawur.rafiq.client.web.BlockReason
import ai.tatawur.rafiq.client.web.PreviewNavigationPolicy
import ai.tatawur.rafiq.client.web.WebDecision
import ai.tatawur.rafiq.client.web.WebOrigin
import ai.tatawur.rafiq.client.web.WebRequestKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How the locked WebView turns its callbacks into policy questions and actions: frames are pages, the "open
 * outside" dialog needs a tap, service workers follow the browser that owns them, and a close destroys the page
 * before it wipes.
 */
class RequestRoutingTest {
    private val preview = WebOrigin("https", "rafiq-server.example.ts.net", 8443)
    private val previewPolicy = PreviewNavigationPolicy(preview, WebOrigin("https", preview.host, 443))

    @Test
    fun a_frame_document_is_a_frame_navigation_and_another_sites_frame_is_blocked() {
        val frame = mapOf("Sec-Fetch-Dest" to "iframe", "Accept" to "*/*")
        val legacyFrame = mapOf("sec-fetch-dest" to "frame")
        val noFetchMetadata = mapOf("Accept" to "text/html,application/xhtml+xml,*/*;q=0.8")
        val script = mapOf("Sec-Fetch-Dest" to "script", "Accept" to "*/*")
        val fetchAskingForHtml = mapOf("Sec-Fetch-Dest" to "empty", "Accept" to "text/html")

        assertEquals(WebRequestKind.FRAME_NAVIGATION, requestKind(false, frame))
        assertEquals(WebRequestKind.FRAME_NAVIGATION, requestKind(false, legacyFrame))
        for (dest in listOf("iframe", "frame", "embed", "object", "fencedframe", "FencedFrame")) {
            assertEquals(
                WebRequestKind.FRAME_NAVIGATION,
                requestKind(false, mapOf("Sec-Fetch-Dest" to dest, "Accept" to "*/*")),
                dest,
            )
        }
        assertEquals(WebRequestKind.FRAME_NAVIGATION, requestKind(false, noFetchMetadata))
        assertEquals(WebRequestKind.SUB_RESOURCE, requestKind(false, script))
        assertEquals(WebRequestKind.SUB_RESOURCE, requestKind(false, fetchAskingForHtml))
        assertEquals(WebRequestKind.SUB_RESOURCE, requestKind(false, emptyMap()))
        assertEquals(WebRequestKind.PAGE_REQUEST, requestKind(true, frame))

        val elsewhere = "https://video.example.com/embed"
        assertEquals(
            WebDecision.Block(BlockReason.OTHER_ORIGIN),
            previewPolicy.decide(elsewhere, requestKind(false, frame)),
        )
        assertEquals(
            WebDecision.Load,
            previewPolicy.decide("https://cdn.example.net/app.js", requestKind(false, script)),
        )
    }

    @Test
    fun only_a_tap_brings_up_the_open_outside_dialog() {
        assertEquals(NavigationAction.OFFER_OUTSIDE, navigationAction(WebDecision.OfferOutside, hasGesture = true))
        assertEquals(NavigationAction.BLOCK, navigationAction(WebDecision.OfferOutside, hasGesture = false))
        assertEquals(NavigationAction.INTERCEPT, navigationAction(WebDecision.Intercept, hasGesture = false))
        assertEquals(NavigationAction.LOAD, navigationAction(WebDecision.Load, hasGesture = false))
    }

    @Test
    fun a_closing_browser_does_not_remove_the_service_worker_policy_of_the_one_opening() {
        val gate = ServiceWorkerGate()
        val closing = Any()
        val opening = Any()
        val url = "https://${preview.host}:8443/sw-cache.js"

        assertFalse(gate.allows(url))
        gate.install(closing, previewPolicy::decide)
        gate.install(opening, previewPolicy::decide)
        gate.uninstall(closing)
        assertTrue(gate.allows(url))

        gate.uninstall(opening)
        assertFalse(gate.allows(url))

        // The sign-in browser installs no policy: its service workers fetch nothing.
        gate.install(opening, null)
        assertFalse(gate.allows(url))
    }

    @Test
    fun closing_destroys_the_page_before_the_wipe_and_flushes_only_once_cookies_are_gone() {
        val steps = mutableListOf<String>()
        var cookiesGone: (() -> Unit)? = null
        val teardown =
            object : BrowserTeardown {
                override fun stopAndClearView() {
                    steps += "clear view"
                }

                override fun destroyView() {
                    steps += "destroy"
                }

                override fun removeCookies(done: () -> Unit) {
                    steps += "remove cookies"
                    cookiesGone = done
                }

                override fun flushCookies() {
                    steps += "flush"
                }

                override fun deleteStorage() {
                    steps += "delete storage"
                }
            }

        closeBrowser(teardown)
        assertEquals(listOf("clear view", "destroy", "remove cookies"), steps)

        cookiesGone?.invoke()
        assertEquals(listOf("clear view", "destroy", "remove cookies", "flush", "delete storage"), steps)
    }
}
