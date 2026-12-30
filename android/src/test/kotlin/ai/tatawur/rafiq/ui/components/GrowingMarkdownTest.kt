package ai.tatawur.rafiq.ui.components

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A streaming reply parsed block by block draws the same blocks as the whole text parsed at once, after every delta,
 * and parses only its tail again.
 */
class GrowingMarkdownTest {
    /** The top-level blocks of [markdown] parsed in one go, as the finished message is. */
    private fun parsedWhole(markdown: String): List<Pair<IElementType, String>> =
        MarkdownParser(GFMFlavourDescriptor())
            .buildMarkdownTreeFromString(markdown)
            .children
            .map { it.type to markdown.substring(it.startOffset, it.endOffset) }

    private fun GrowingMarkdown.blocks(): List<ASTNode> = snapshot.value.stableAst + snapshot.value.unstableAstTail

    private fun GrowingMarkdown.drawn(): List<Pair<IElementType, String>> {
        val text = content.toString()
        return blocks().map { it.type to text.substring(it.startOffset, it.endOffset) }
    }

    /** Feeds [deltas] one at a time, as a reply arrives, and checks the blocks after each against a whole parse. */
    private fun streams(vararg deltas: String): GrowingMarkdown {
        var state: GrowingMarkdown? = null
        var text = ""
        for (delta in deltas) {
            text += delta
            val next = state.feedOrRestart(text)
            if (state != null) assertSame(state, next, "an append keeps the state")
            state = next
            assertEquals(parsedWhole(text), state.drawn(), "after ${text.length} characters")
        }
        return checkNotNull(state)
    }

    @Test
    fun paragraphs_and_a_list_streamed_in_small_deltas_draw_as_the_whole_text_does() {
        val reply =
            "### Findings\n\nThe forecast client reads the key in **two** places.\n\n- `Client.kt`\n- `Cache.kt`\n"
        streams(*reply.chunked(3).toTypedArray())
    }

    @Test
    fun a_code_fence_opened_and_closed_across_deltas_is_code_until_it_closes_and_then_stays_put() {
        val state = streams("Run this:\n\n```kot", "lin\nval a = 1\n\n", "val b = 2\n``", "`\n\nThen the ", "build.")

        val fence = state.blocks().single { it.type == MarkdownElementTypes.CODE_FENCE }
        assertTrue(fence in state.snapshot.value.stableAst, "a closed fence with text after it is stable")
    }

    @Test
    fun a_table_growing_row_by_row_draws_as_the_whole_text_does() {
        val state =
            streams(
                "| City | High |\n",
                "|---|--:|\n",
                "| Lisbon | 21 |\n",
                "| Porto | 1",
                "8 |\n",
                "\nDone.",
            )

        assertEquals(1, state.blocks().count { it.type == GFMElementTypes.TABLE })
    }

    @Test
    fun a_link_split_across_deltas_is_one_link_once_it_closes() {
        val state = streams("See [the gui", "de](https://exa", "mple.com/guide) first.")

        val text = state.content.toString()
        val link = state.blocks().flatMap { it.descendants() }.single { it.type == MarkdownElementTypes.INLINE_LINK }
        assertEquals("[the guide](https://example.com/guide)", text.substring(link.startOffset, link.endOffset))
    }

    @Test
    fun a_reference_definition_that_arrives_later_is_handed_to_the_renderer() {
        val state = streams("See [the guide][guide].\n\n", "[guide]: https://example.com/guide\n")

        assertEquals("https://example.com/guide", state.referenceLinkHandler.find("[guide]"))
    }

    @Test
    fun a_rewritten_reply_starts_over_with_only_the_new_text() {
        val first = streams("Checking the forecast client and the cache in the weather-app.\n\nThe key is read twice")

        val rewritten = "The key is read once."
        assertFalse(first.feed(rewritten))
        val next = first.feedOrRestart(rewritten)

        assertNotSame(first, next)
        assertEquals(rewritten, next.content.toString())
        assertEquals(parsedWhole(rewritten), next.drawn())
    }

    @Test
    fun a_reply_cut_short_mid_block_starts_over() {
        val first = streams("Run the **tests** first.\n\nThen the build and the li")

        val shorter = "Run the **tests** first.\n\nThen"
        val next = first.feedOrRestart(shorter)

        assertNotSame(first, next)
        assertEquals(parsedWhole(shorter), next.drawn())
    }

    @Test
    fun the_same_text_again_changes_nothing() {
        val state = streams("One.\n\nTwo.")
        val before = state.snapshot.value

        assertTrue(state.feed("One.\n\nTwo."))
        assertSame(before, state.snapshot.value)
    }

    // What keeps the screen from building a finished paragraph again: the renderer skips a block whose node it has
    // already drawn, and only the tail is parsed again.
    @Test
    fun a_finished_block_keeps_its_node_and_the_part_parsed_again_stays_short_as_the_reply_grows() {
        var state: GrowingMarkdown? = null
        var text = ""
        val first = mutableListOf<ASTNode>()
        var longestTail = 0
        repeat(PARAGRAPHS) { n ->
            for (word in "Paragraph $n of the reply about the weather-app forecast client.".split(" ")) {
                text += "$word "
                state = state.feedOrRestart(text)
                val snapshot = checkNotNull(state).snapshot.value
                longestTail = maxOf(longestTail, snapshot.unstableAstTail.sumOf { it.endOffset - it.startOffset })
                if (first.isEmpty() && snapshot.stableAst.isNotEmpty()) first += snapshot.stableAst
            }
            text += "\n\n"
        }
        val stable = checkNotNull(state).snapshot.value.stableAst

        assertTrue(text.length > PARAGRAPHS * PARAGRAPH_MIN, "the reply grew to ${text.length} characters")
        assertSame(first.first(), stable.first(), "the first paragraph keeps its node")
        assertTrue(longestTail < TAIL_MAX, "the tail parsed again reached $longestTail characters")
    }

    private fun ASTNode.descendants(): List<ASTNode> = listOf(this) + children.flatMap { it.descendants() }

    private companion object {
        const val PARAGRAPHS = 200
        const val PARAGRAPH_MIN = 50
        const val TAIL_MAX = 200
    }
}
