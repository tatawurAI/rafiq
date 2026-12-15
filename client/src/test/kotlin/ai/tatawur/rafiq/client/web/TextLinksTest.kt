package ai.tatawur.rafiq.client.web

import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/** URLs in a tool's output become tappable, without the punctuation around them. */
class TextLinksTest {
    private fun links(text: String) = findLinks(text).map { text.substring(it) }

    @Test
    fun finds_each_url_without_the_sentence_around_it() {
        val output =
            """
            Open this URL to sign in: https://login.example.com/authorize?client_id=cli&state=s1.
            Local: http://localhost:5173/, Network: http://0.0.0.0:5173/
            (docs at https://example.com/docs/setup) and "https://example.com/q?a=1".
            """.trimIndent()

        assertEquals(
            listOf(
                "https://login.example.com/authorize?client_id=cli&state=s1",
                "http://localhost:5173/",
                "http://0.0.0.0:5173/",
                "https://example.com/docs/setup",
                "https://example.com/q?a=1",
            ),
            links(output),
        )
    }

    @Test
    fun keeps_brackets_that_belong_to_the_url() {
        assertEquals(
            listOf("https://en.example.org/wiki/Kotlin_(language)"),
            links("See https://en.example.org/wiki/Kotlin_(language)."),
        )
    }

    @Test
    fun finds_nothing_that_is_not_a_web_url() {
        assertEquals(emptyList(), links("ssh://example.com file:///etc/passwd http:// and plain text"))
    }

    @Test
    fun drops_markdown_emphasis_around_a_url() {
        assertEquals(listOf("https://example.com/a"), links("**https://example.com/a**"))
        assertEquals(listOf("https://x.com"), links("*https://x.com*"))
        assertEquals(listOf("https://x.com"), links("_https://x.com_"))
        assertEquals(listOf("https://x.com"), links("~~https://x.com~~"))
        assertEquals(listOf("https://x.com/a"), links("see **https://x.com/a**."))
    }

    @Test
    fun keeps_emphasis_characters_that_are_part_of_the_path() {
        assertEquals(listOf("https://x.com/snake_case_"), links("https://x.com/snake_case_"))
        assertEquals(listOf("https://x.com/~user/~"), links("https://x.com/~user/~"))
    }

    // Quadratic trimming would take minutes on 200 000 closers; linear trimming takes milliseconds. The
    // separate thread lets the timeout fail the test instead of waiting for the loop to finish.
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun trimming_is_linear_in_what_follows_the_url() {
        assertEquals(listOf("https://a"), links("https://a" + ")".repeat(200_000)))
        assertEquals(listOf("https://a"), links("https://a" + "*".repeat(200_000)))
        val longPath = "https://a/" + "b".repeat(200_000)
        assertEquals(listOf(longPath), links(longPath + "*".repeat(200_000)))
    }
}
