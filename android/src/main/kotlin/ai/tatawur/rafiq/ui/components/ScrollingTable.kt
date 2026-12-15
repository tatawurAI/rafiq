package ai.tatawur.rafiq.ui.components

import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import com.mikepenz.markdown.annotator.AnnotatorSettings
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import org.intellij.markdown.ast.ASTNode

/**
 * A markdown table that scrolls sideways as one piece, with the edge that has more table past it
 * faded, so a wide table reads as "scroll for more" and not as cut off.
 *
 * Each column is as wide as its widest cell up to [RafiqTheme.spacing]'s `tableColumnMax`, and
 * longer cells wrap inside that width. No cell is truncated. A table that fits the bubble does not
 * scroll. [node] is the `TABLE` node parsed from [content].
 */
@Composable
internal fun ScrollingTable(
    content: String,
    node: ASTNode,
    style: TextStyle,
) {
    val shape = remember(content, node) { tableShape(content, node) }
    if (shape.columnCount == 0) return
    val spacing = RafiqTheme.spacing
    val settings = annotatorSettings()
    val headerStyle = style.copy(fontWeight = FontWeight.SemiBold)
    val header = remember(shape, headerStyle) { shape.header.map { cellText(content, it, headerStyle, settings) } }
    val rows =
        remember(shape, style) { shape.rows.map { row -> row.map { cellText(content, it, style, settings) } } }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val cellPaddingPx = with(density) { (spacing.small * 2).roundToPx() }
    val natural =
        remember(header, rows, headerStyle, style, density) {
            List(shape.columnCount) { column ->
                val widest =
                    (rows.map { it[column] to style } + (header[column] to headerStyle)).maxOf { (text, cellStyle) ->
                        measurer.measure(text, cellStyle, softWrap = false, maxLines = 1).size.width
                    }
                // One pixel of slack: the width goes through dp and back, and a rounding loss of
                // one pixel would wrap the last word of a cell that fits.
                widest + cellPaddingPx + 1
            }
        }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = spacing.small)) {
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val capPx = with(density) { spacing.tableColumnMax.roundToPx() }
        val widths = with(density) { fitColumnWidths(natural, capPx, available).map { it.toDp() } }
        val scroll = rememberScrollState()
        Column(Modifier.horizontalFadingEdges(scroll).horizontalScroll(scroll)) {
            TableRow(header, widths, shape.alignments, headerStyle)
            rows.forEach { row ->
                HorizontalDivider(
                    modifier = Modifier.width(widths.fold(Dp(0f)) { total, width -> total + width }),
                    thickness = spacing.hairline,
                    color = RafiqTheme.colors.border,
                )
                TableRow(row, widths, shape.alignments, style)
            }
        }
    }
}

@Composable
private fun TableRow(
    cells: List<AnnotatedString>,
    widths: List<Dp>,
    alignments: List<ColumnAlignment>,
    style: TextStyle,
) {
    val spacing = RafiqTheme.spacing
    Row {
        cells.forEachIndexed { column, text ->
            val laidOut = remember { LaidOut() }
            Text(
                text = text,
                style = style,
                textAlign =
                    when (alignments[column]) {
                        ColumnAlignment.START -> TextAlign.Start
                        ColumnAlignment.CENTER -> TextAlign.Center
                        ColumnAlignment.END -> TextAlign.End
                    },
                onTextLayout = { laidOut.result = it },
                modifier =
                    Modifier
                        .width(widths[column])
                        .padding(horizontal = spacing.small, vertical = spacing.xSmall)
                        .copyLinkOnLongPress(LocalLinkLongPress.current, laidOut)
                        .copyLinkActions(LocalLinkLongPress.current, text),
            )
        }
    }
}

/** A cell's inline markdown as styled text, without the spaces around it. A missing cell is empty. */
private fun cellText(
    content: String,
    cell: ASTNode?,
    style: TextStyle,
    settings: AnnotatorSettings,
): AnnotatedString {
    val text =
        buildAnnotatedString {
            if (cell != null) {
                withStyle(style.toSpanStyle()) { buildMarkdownAnnotatedString(content, cell, settings) }
            }
        }
    // An all-blank cell has no first non-blank character, and the range collapses to empty.
    val start = text.text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    val end = text.text.indexOfLast { !it.isWhitespace() } + 1
    return text.subSequence(start, maxOf(start, end))
}
