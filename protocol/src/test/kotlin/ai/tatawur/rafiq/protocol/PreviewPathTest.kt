package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.PreviewPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which paths a preview may open at. The redirect after the ticket swap must never leave the preview's origin. */
class PreviewPathTest {
    @Test
    fun no_path_lands_on_the_root() {
        assertEquals("/", PreviewPath.accept(null))
    }

    @Test
    fun a_same_origin_path_with_a_query_is_kept_as_sent() {
        for (path in listOf(
            "/",
            "/api/health",
            "/docs/index.html?tab=2&q=a%20b",
            "/%E2%9C%93",
            "/a/b/",
            "/.well-known/x",
        )) {
            assertEquals(path, PreviewPath.accept(path), path)
        }
    }

    @Test
    fun anything_that_could_name_another_origin_is_refused() {
        val refused =
            listOf(
                "",
                "api/health",
                "https://example.test/",
                "//example.test/",
                "/\\example.test/",
                "/a\\b",
                "javascript:alert(1)",
                " /api",
            )
        for (path in refused) assertNull(PreviewPath.accept(path), path)
    }

    @Test
    fun control_space_and_non_ascii_characters_are_refused_so_the_header_cannot_be_split() {
        for (path in listOf("/a\r\nSet-Cookie: x=1", "/a\tb", "/a b", "/café", "/‮gnp", "/a\u0000")) {
            assertNull(PreviewPath.accept(path), path)
        }
    }

    @Test
    fun a_fragment_a_dot_segment_or_the_proxys_own_paths_are_refused() {
        val refused =
            listOf(
                "/page#top",
                "/a/../__rafiq/enter",
                "/./x",
                "/a/..",
                "/%2e%2E/x",
                "/__rafiq/enter",
                "/__rafiq/enter?ticket=x",
                "/__rafiq/",
            )
        for (path in refused) assertNull(PreviewPath.accept(path), path)
    }

    @Test
    fun a_path_is_at_most_2048_characters() {
        val longest = "/" + "a".repeat(PreviewPath.MAX_CHARS - 1)
        assertEquals(longest, PreviewPath.accept(longest))
        assertNull(PreviewPath.accept(longest + "a"))
    }
}
