package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.max

/** How a line of code is drawn. */
enum class CodeTone { PLAIN, ADDED, REMOVED, HUNK, META }

/**
 * One line of the code view.
 *
 * @property number the line number in the gutter, or null for none.
 * @property marker `+` or `-` for a changed line, else empty.
 */
@Immutable
data class CodeLine(
    val number: Int?,
    val marker: String,
    val text: String,
    val tone: CodeTone,
)

/**
 * A patch as code lines. The file headers are left out, because the viewer names the file. An added line
 * shows its new number and a removed line its old one.
 */
internal fun patchCodeLines(lines: List<PatchLine>): List<CodeLine> =
    lines.mapNotNull { line ->
        when (line.kind) {
            PatchLineKind.HEADER -> null
            PatchLineKind.HUNK -> CodeLine(null, "", line.text, CodeTone.HUNK)
            PatchLineKind.META, PatchLineKind.NOTE -> CodeLine(null, "", line.text, CodeTone.META)
            PatchLineKind.ADDED -> CodeLine(line.newNumber, "+", untab(line.text), CodeTone.ADDED)
            PatchLineKind.REMOVED -> CodeLine(line.oldNumber, "-", untab(line.text), CodeTone.REMOVED)
            PatchLineKind.CONTEXT -> CodeLine(line.newNumber, "", untab(line.text), CodeTone.PLAIN)
        }
    }

/** A file's lines as code lines, numbered from one. */
internal fun textCodeLines(lines: List<String>): List<CodeLine> =
    lines.mapIndexed { index, text -> CodeLine(index + 1, "", untab(text), CodeTone.PLAIN) }

// A tab has no fixed width in a Text, so it becomes four spaces to keep indents lined up.
private fun untab(text: String): String = if ('\t' in text) text.replace("\t", "    ") else text

/** Lines longer than this are cut when lines scroll sideways, so one huge line cannot make the row too wide. */
internal const val MAX_SCROLL_CHARS = 2000

/** True when some line is cut while lines scroll sideways. */
internal fun hasCutLines(lines: List<CodeLine>): Boolean = lines.any { it.text.length > MAX_SCROLL_CHARS }

/**
 * Lines of code in monospace with a line number gutter. With [wrap], long lines wrap to the width. Without it,
 * every line keeps to one row and the whole block scrolls sideways together, so indents stay lined up.
 *
 * @param header items above the lines, such as notes about the file, scrolling with them.
 */
@Composable
internal fun CodeLines(
    lines: List<CodeLine>,
    wrap: Boolean,
    modifier: Modifier = Modifier,
    header: LazyListScope.() -> Unit = {},
) {
    val spacing = RafiqTheme.spacing
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = plexMono)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val charWidth =
        remember(style, density) {
            with(density) {
                measurer
                    .measure("0", style)
                    .size.width
                    .toDp()
            }
        }
    val digits = remember(lines) { (lines.maxOfOrNull { it.number ?: 0 } ?: 0).toString().length }
    val gutter = charWidth * digits
    val markerWidth = charWidth * 2
    val longest = remember(lines) { minOf(lines.maxOfOrNull { it.text.length } ?: 0, MAX_SCROLL_CHARS) }
    BoxWithConstraints(modifier = modifier) {
        val rowWidth = max(maxWidth, gutter + markerWidth + charWidth * longest + spacing.medium * 2)
        val list =
            @Composable { listModifier: Modifier ->
                LazyColumn(modifier = listModifier) {
                    header()
                    itemsIndexed(lines) { _, line -> CodeRow(line, wrap, style, gutter, markerWidth) }
                }
            }
        if (wrap) {
            list(Modifier.fillMaxSize())
        } else {
            Box(modifier = Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                list(Modifier.width(rowWidth).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun CodeRow(
    line: CodeLine,
    wrap: Boolean,
    style: TextStyle,
    gutter: Dp,
    markerWidth: Dp,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val tone = toneColors(line.tone)
    val markerDescription =
        when (line.tone) {
            CodeTone.ADDED -> stringResource(R.string.code_line_added)
            CodeTone.REMOVED -> stringResource(R.string.code_line_removed)
            else -> null
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(if (tone.background != null) Modifier.background(tone.background) else Modifier)
                .padding(horizontal = spacing.small),
    ) {
        Text(
            text = line.number?.toString().orEmpty(),
            modifier = Modifier.width(gutter),
            style = style,
            color = colors.textMuted,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
        Text(
            text = line.marker,
            modifier =
                Modifier
                    .width(markerWidth)
                    .semantics { markerDescription?.let { contentDescription = it } },
            style = style,
            color = tone.marker,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        Text(
            text = if (wrap) line.text else line.text.take(MAX_SCROLL_CHARS),
            modifier = Modifier.weight(1f),
            style = style,
            color = tone.text,
            softWrap = wrap,
            maxLines = if (wrap) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Clip,
        )
    }
}

/** The colours of one line of code. A null [background] leaves the ground showing. */
private class ToneColors(
    val background: Color?,
    val marker: Color,
    val text: Color,
)

@Composable
private fun toneColors(tone: CodeTone): ToneColors {
    val colors = RafiqTheme.colors
    return when (tone) {
        CodeTone.ADDED -> ToneColors(colors.accent.copy(alpha = CHANGED_LINE_ALPHA), colors.accent, colors.text)
        CodeTone.REMOVED -> ToneColors(colors.deletion.copy(alpha = CHANGED_LINE_ALPHA), colors.deletion, colors.text)
        CodeTone.HUNK -> ToneColors(colors.surface, colors.textMuted, colors.textMuted)
        CodeTone.META -> ToneColors(null, colors.textMuted, colors.textMuted)
        CodeTone.PLAIN -> ToneColors(null, colors.textMuted, colors.text)
    }
}

// Enough tint to tell changed lines apart without hurting the text's contrast.
private const val CHANGED_LINE_ALPHA = 0.14f
