package ai.tatawur.rafiq.ui.components

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A paragraph of a streaming reply keeps its styled text while a later paragraph grows. */
class ParagraphKeyTest {
    private fun paragraphs(content: String): List<ASTNode> =
        MarkdownParser(GFMFlavourDescriptor())
            .buildMarkdownTreeFromString(content)
            .children
            .filter { it.type == MarkdownElementTypes.PARAGRAPH }

    @Test
    fun a_paragraph_keeps_its_key_while_the_text_after_it_grows() {
        val before = "Run the **tests** first.\n\nThen the"
        val after = "Run the **tests** first.\n\nThen the build"

        val first = paragraphKey(before, paragraphs(before)[0])

        assertEquals(first, paragraphKey(after, paragraphs(after)[0]))
        assertNotEquals(paragraphKey(before, paragraphs(before)[1]), paragraphKey(after, paragraphs(after)[1]))
    }

    // A definition further down can turn the label into a link, so the paragraph is built again as the reply grows.
    @Test
    fun a_paragraph_with_a_reference_link_changes_its_key_with_the_whole_text() {
        val before = "See [the guide][guide].\n\nMore"
        val after = "See [the guide][guide].\n\nMore\n\n[guide]: https://example.com/guide"

        assertNotEquals(paragraphKey(before, paragraphs(before)[0]), paragraphKey(after, paragraphs(after)[0]))
    }
}
