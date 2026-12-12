package ai.tatawur.rafiq.ui.components

import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class TableShapeTest {
    @Test
    fun a_table_reads_as_header_rows_and_cells_with_their_inline_markdown() {
        val content =
            """
            | File | Change | Risk |
            |---|---|---|
            | `Client.kt` | Reads the key **once** | Low |
            | [Cache.kt](https://example.com) | Drops a copy | Medium |
            """.trimIndent()

        val shape = tableShape(content, parseTable(content))

        assertEquals(listOf("File", "Change", "Risk"), shape.header.texts(content))
        assertEquals(
            listOf(
                listOf("`Client.kt`", "Reads the key **once**", "Low"),
                listOf("[Cache.kt](https://example.com)", "Drops a copy", "Medium"),
            ),
            shape.rows.map { it.texts(content) },
        )
    }

    @Test
    fun the_delimiter_row_sets_each_columns_alignment() {
        val content =
            """
            | Name | Status | Count | Note |
            |:--|:-:|--:|---|
            | api-server | up | 3 | fine |
            """.trimIndent()

        val shape = tableShape(content, parseTable(content))

        assertEquals(
            listOf(ColumnAlignment.START, ColumnAlignment.CENTER, ColumnAlignment.END, ColumnAlignment.START),
            shape.alignments,
        )
    }

    // GFM takes the column count from the header, so a ragged row must not shift or add columns.
    @Test
    fun short_rows_are_padded_and_long_rows_are_cut_to_the_header() {
        val content =
            """
            | A | B | C |
            |---|---|---|
            | one |
            | 1 | 2 | 3 | 4 |
            """.trimIndent()

        val shape = tableShape(content, parseTable(content))

        assertEquals(3, shape.columnCount)
        assertEquals(listOf(listOf("one", null, null), listOf("1", "2", "3")), shape.rows.map { it.texts(content) })
    }

    @Test
    fun a_table_that_fits_keeps_its_natural_column_widths() {
        assertEquals(listOf(80, 120), fitColumnWidths(listOf(80, 120), cap = 100, available = 300))
    }

    @Test
    fun a_wide_table_caps_its_widest_columns_and_scrolls() {
        assertEquals(
            listOf(80, 100, 100, 100),
            fitColumnWidths(listOf(80, 500, 300, 100), cap = 100, available = 300),
        )
    }

    // Capping alone would leave a table narrower than the bubble with its long column wrapped.
    @Test
    fun room_left_after_capping_goes_back_to_the_capped_columns() {
        assertEquals(listOf(50, 250), fitColumnWidths(listOf(50, 400), cap = 100, available = 300))
    }

    private fun parseTable(content: String): ASTNode {
        val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(content)
        return checkNotNull(root.find { it.type == GFMElementTypes.TABLE }) { "no table in the fixture" }
    }

    private fun ASTNode.find(predicate: (ASTNode) -> Boolean): ASTNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun List<ASTNode?>.texts(content: String): List<String?> =
        map { it?.getTextInNode(content)?.toString()?.trim() }
}
