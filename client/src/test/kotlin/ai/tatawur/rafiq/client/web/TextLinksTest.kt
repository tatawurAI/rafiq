package ai.tatawur.rafiq.client.web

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
}
