package ai.tatawur.rafiq.ui.components

import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

/** How a table column lines up its cells, as the separator row (`:--`, `:-:`, `--:`) asks. */
enum class ColumnAlignment { START, CENTER, END }

/**
 * The rows, cells and column alignment of one GFM table, read from the parser's tree so the cells
 * keep their inline markdown (bold, code, links) for rendering.
 *
 * Every row has exactly [columnCount] entries. GFM takes the column count from the header: a short
 * row is padded with null cells and the extra cells of a long row are dropped.
 */
data class TableShape(
    val header: List<ASTNode?>,
    val rows: List<List<ASTNode?>>,
    val alignments: List<ColumnAlignment>,
) {
    val columnCount: Int get() = header.size
}

/** Reads [table], a `TABLE` node parsed from [content], into a [TableShape]. */
fun tableShape(
    content: String,
    table: ASTNode,
): TableShape {
    val headerCells =
        table.children
            .firstOrNull { it.type == GFMElementTypes.HEADER }
            ?.cells()
            .orEmpty()
    val columnCount = headerCells.size
    val rows =
        table.children
            .filter { it.type == GFMElementTypes.ROW }
            .map { row -> row.cells().padOrDrop(columnCount) }
    // Inside TABLE the delimiter row is a single TABLE_SEPARATOR token. The pipes between cells are
    // TABLE_SEPARATOR tokens too, but they sit inside HEADER and ROW, not directly under TABLE.
    val delimiterRow =
        table.children
            .firstOrNull { it.type == GFMTokenTypes.TABLE_SEPARATOR }
            ?.getTextInNode(content)
            ?.toString()
            .orEmpty()
    val alignments = columnAlignments(delimiterRow).padOrDrop(columnCount).map { it ?: ColumnAlignment.START }
    return TableShape(header = headerCells, rows = rows, alignments = alignments)
}

/** Parses a delimiter row such as `| :-- | :-: | --: |` into one alignment per column. */
fun columnAlignments(delimiterRow: String): List<ColumnAlignment> =
    delimiterRow
        .trim()
        .removePrefix("|")
        .removeSuffix("|")
        .split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map {
            when {
                it.startsWith(':') && it.endsWith(':') -> ColumnAlignment.CENTER
                it.endsWith(':') -> ColumnAlignment.END
                else -> ColumnAlignment.START
            }
        }

/**
 * Picks a width for each column, in pixels, from [natural]: the width each column's widest cell
 * needs on one line.
 *
 * A table whose natural widths fit in [available] keeps them. Otherwise each column is held to
 * [cap], so one long cell wraps instead of pushing every other column off screen. Room left over
 * after capping goes back to the capped columns, in proportion to how much each one lost, so a
 * table that is only a little too wide still fills the space it has. The result can be wider than
 * [available]: the table then scrolls sideways.
 */
fun fitColumnWidths(
    natural: List<Int>,
    cap: Int,
    available: Int,
): List<Int> {
    val capped = natural.map { minOf(it, cap) }
    val lost = natural.zip(capped) { n, c -> n - c }
    val totalLost = lost.sum()
    // Never hand back more than capping took, so a table that fits comes out at its natural widths.
    val spare = (available - capped.sum()).coerceIn(0, totalLost)
    // Long arithmetic: pixel widths times pixel spare can pass Int.MAX_VALUE on a wide table.
    return if (totalLost == 0) capped else capped.zip(lost) { c, l -> c + (l.toLong() * spare / totalLost).toInt() }
}

private fun ASTNode.cells(): List<ASTNode> = children.filter { it.type == GFMTokenTypes.CELL }

private fun <T> List<T>.padOrDrop(size: Int): List<T?> = List(size) { getOrNull(it) }
