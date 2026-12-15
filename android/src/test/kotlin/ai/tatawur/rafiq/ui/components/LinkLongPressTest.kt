package ai.tatawur.rafiq.ui.components

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import com.mikepenz.markdown.annotator.DefaultAnnotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.model.markdownAnnotator
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A long-press copies the link under the finger: the character it lands on must map to that link and no other. */
class LinkLongPressTest {
    private val text =
        buildAnnotatedString {
            append("see ")
            withLink(LinkAnnotation.Url("https://example.com/a")) { append("docs") }
            withLink(LinkAnnotation.Url("https://example.com/b")) { append("api") }
            append(" or ")
            withLink(LinkAnnotation.Clickable("menu") {}) { append("menu") }
        }

    @Test
    fun each_character_of_a_link_maps_to_that_link_and_its_neighbours_do_not() {
        val urls = text.indices.map { text.urlAt(it) }

        assertEquals(
            List(4) { null } + List(4) { "https://example.com/a" } + List(3) { "https://example.com/b" } +
                List(8) { null },
            urls,
        )
    }

    @Test
    fun an_index_outside_the_text_maps_to_no_link() {
        assertEquals(null, text.urlAt(-1))
        assertEquals(null, text.urlAt(text.length))
    }

    @Test
    fun talkback_offers_to_copy_each_web_link_by_its_text_in_reading_order() {
        assertEquals(
            listOf(HeldLink("docs", "https://example.com/a"), HeldLink("api", "https://example.com/b")),
            text.heldLinks(),
        )
    }

    @Test
    fun a_markdown_link_and_a_bare_url_are_links_a_long_press_finds() {
        val content = "Read [the docs](https://example.com/docs) or https://example.com/raw today"
        val settings =
            DefaultAnnotatorSettings(
                linkTextSpanStyle = TextLinkStyles(SpanStyle()),
                codeSpanStyle = SpanStyle(),
                annotator = markdownAnnotator(),
                highlightSpanStyle = SpanStyle(),
            )
        val built = content.buildMarkdownAnnotatedString(TextStyle(), settings)

        val docs = built.text.indexOf("the docs")
        val raw = built.text.indexOf("https://example.com/raw")
        assertEquals("https://example.com/docs", built.urlAt(docs))
        assertEquals("https://example.com/docs", built.urlAt(docs + "the docs".length - 1))
        assertEquals(null, built.urlAt(docs + "the docs".length))
        assertEquals("https://example.com/raw", built.urlAt(raw))
        assertEquals(null, built.urlAt(0))
    }
}
