package ai.tatawur.rafiq.files

/** How a line of code is drawn. */
enum class CodeTone { PLAIN, ADDED, REMOVED, HUNK, META }

/**
 * One row of the code view.
 *
 * @property number the line number in the gutter, or null for none, as on a continuation row.
 * @property marker `+` or `-` for a changed line, else empty.
 * @property text at most [MAX_ROW_CHARS] characters.
 */
data class CodeLine(
    val number: Int?,
    val marker: String,
    val text: String,
    val tone: CodeTone,
)

/**
 * A patch or a file, ready to draw: built once off the main thread, so composing it maps nothing.
 *
 * Not a data class on purpose: two bodies are the same only when they are the same object, so comparing them
 * never walks a million rows.
 *
 * @property digits how many digits the widest line number has, for the gutter.
 * @property longest the length of the longest row, at most [MAX_ROW_CHARS].
 */
class CodeText(
    val lines: List<CodeLine>,
) {
    val digits: Int = (lines.maxOfOrNull { it.number ?: 0 } ?: 0).toString().length
    val longest: Int = lines.maxOfOrNull { it.text.length } ?: 0

    companion object {
        /** A patch's rows. The file headers are left out, because the viewer names the file. */
        fun ofPatch(lines: List<PatchLine>): CodeText = CodeText(splitLong(patchCodeLines(lines)))

        /** A file's rows, numbered from one. */
        fun ofFile(lines: List<String>): CodeText =
            CodeText(
                splitLong(
                    lines.mapIndexed {
                        index,
                        text,
                        ->
                        CodeLine(index + 1, "", untab(text), CodeTone.PLAIN)
                    },
                ),
            )
    }
}

/**
 * The longest row the code view draws. A longer line, such as a minified file, continues on further rows,
 * so no single Text ever holds a huge line.
 */
const val MAX_ROW_CHARS = 2000

/** An added line shows its new number, a removed line its old one, and a context line its new one. */
private fun patchCodeLines(lines: List<PatchLine>): List<CodeLine> =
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

/** Splits rows over [MAX_ROW_CHARS] into continuation rows with the same tone and no number or marker. */
private fun splitLong(lines: List<CodeLine>): List<CodeLine> {
    if (lines.none { it.text.length > MAX_ROW_CHARS }) return lines
    return lines.flatMap { line ->
        if (line.text.length <= MAX_ROW_CHARS) {
            listOf(line)
        } else {
            line.text.chunked(MAX_ROW_CHARS).mapIndexed { index, part ->
                if (index == 0) line.copy(text = part) else CodeLine(null, "", part, line.tone)
            }
        }
    }
}

// A tab has no fixed width in a Text, so it becomes four spaces to keep indents lined up.
private fun untab(text: String): String = if ('\t' in text) text.replace("\t", "    ") else text
