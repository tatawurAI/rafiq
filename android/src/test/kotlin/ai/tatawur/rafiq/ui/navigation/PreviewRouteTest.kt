package ai.tatawur.rafiq.ui.navigation

import org.junit.jupiter.api.Test
import java.net.URLDecoder
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The preview browser's route carries the path it lands at. Navigation decodes an argument exactly once, as
 * `Uri.decode` does, so the path must come out exactly as it went in, with its own `%XX` left alone.
 */
class PreviewRouteTest {
    @Test
    fun a_path_survives_the_route_with_exactly_one_decode() {
        for (path in listOf("/a?q=%20b&c", "/caf%C3%A9?x=1+2", "/docs/#?=&%", "/a b")) {
            val route = WebRoutes.preview("ses 1", "pv/1", path)
            assertEquals(path, decodeOnce(route.substringAfter("?${WebRoutes.PREVIEW_PATH}=")), route)
            // Nothing in the argument can end it early or start another one.
            assertFalse(route.substringAfter("?").drop(1).any { it in "?&#/ " }, route)
        }
    }

    @Test
    fun the_root_leaves_the_route_as_a_plain_open_had_it() {
        assertEquals("session/ses%201/preview/pv%2F1", WebRoutes.preview("ses 1", "pv/1", "/"))
    }

    // Uri.decode, for text routeEncode wrote: it never writes '+', so URLDecoder reads it the same way.
    private fun decodeOnce(text: String): String = URLDecoder.decode(text, Charsets.UTF_8)
}
