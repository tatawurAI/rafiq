package ai.tatawur.rafiq.files

/** What a line of a unified diff is, for how the patch view styles it. */
enum class PatchLineKind {
    /** `diff --git`, `index`, `---` and `+++`. The screen already names the file, so it hides these. */
    HEADER,

    /** Other lines about the file, such as a mode change, a rename or "Binary files differ". */
    META,

    /** `@@ -1,4 +1,5 @@`: where the next lines sit in the file. */
    HUNK,
    ADDED,
    REMOVED,
    CONTEXT,

    /** `\ No newline at end of file`. */
    NOTE,
}

/**
 * One line of a patch.
 *
 * @property text the line without its leading `+`, `-` or space for [PatchLineKind.ADDED],
 *   [PatchLineKind.REMOVED] and [PatchLineKind.CONTEXT]. Other kinds keep the whole line.
 * @property oldNumber the line's number in the old file, for removed and context lines. Null otherwise.
 * @property newNumber the line's number in the new file, for added and context lines. Null otherwise.
 */
data class PatchLine(
    val kind: PatchLineKind,
    val text: String,
    val oldNumber: Int? = null,
    val newNumber: Int? = null,
)

/**
 * Splits a unified diff, as `git diff` prints it, into classified lines with their line numbers.
 *
 * Inside a hunk the counts in its `@@` line decide where it ends, so a removed line that reads `-- x` or an
 * added line that reads `++ y` is never mistaken for a file header. A patch cut short ends wherever it was cut.
 */
fun parsePatch(patch: String): List<PatchLine> {
    if (patch.isEmpty()) return emptyList()
    val lines = patch.removeSuffix("\n").split('\n')
    val out = ArrayList<PatchLine>(lines.size)
    var hunk: HunkCursor? = null
    for (raw in lines) {
        val line = raw.removeSuffix("\r")
        val current = hunk
        when {
            line.startsWith("diff --git ") -> {
                hunk = null
                out += PatchLine(PatchLineKind.HEADER, line)
            }

            current != null && current.open -> {
                out += current.take(line)
            }

            line.startsWith("@@") -> {
                hunk = HunkCursor.parse(line)
                out += PatchLine(PatchLineKind.HUNK, line)
            }

            line.startsWith("index ") || line.startsWith("--- ") || line.startsWith("+++ ") -> {
                out += PatchLine(PatchLineKind.HEADER, line)
            }

            line.startsWith("\\") -> {
                out += PatchLine(PatchLineKind.NOTE, line)
            }

            else -> {
                out += PatchLine(PatchLineKind.META, line)
            }
        }
    }
    return out
}

/** Where a hunk has got to: the next line numbers and how many old and new lines it still holds. */
private class HunkCursor(
    var old: Int,
    var new: Int,
    var oldLeft: Int,
    var newLeft: Int,
) {
    val open: Boolean get() = oldLeft > 0 || newLeft > 0

    fun take(line: String): PatchLine {
        val body = if (line.isEmpty()) "" else line.substring(1)
        return when {
            line.startsWith("+") -> {
                newLeft--
                PatchLine(PatchLineKind.ADDED, body, newNumber = new++)
            }

            line.startsWith("-") -> {
                oldLeft--
                PatchLine(PatchLineKind.REMOVED, body, oldNumber = old++)
            }

            line.startsWith("\\") -> {
                PatchLine(PatchLineKind.NOTE, line)
            }

            // A space, or an empty line from a tool that trims trailing spaces.
            else -> {
                oldLeft--
                newLeft--
                PatchLine(PatchLineKind.CONTEXT, body, oldNumber = old++, newNumber = new++)
            }
        }
    }

    companion object {
        private const val OLD_START = 1
        private const val OLD_COUNT = 2
        private const val NEW_START = 3
        private const val NEW_COUNT = 4
        private val HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

        /** The cursor for a hunk's `@@` line, or a closed one when the line does not parse. */
        fun parse(line: String): HunkCursor {
            val match = HEADER.find(line) ?: return HunkCursor(0, 0, 0, 0)
            val groups = match.groupValues
            // A count left out means one line.
            return HunkCursor(
                old = groups[OLD_START].toInt(),
                new = groups[NEW_START].toInt(),
                oldLeft = groups[OLD_COUNT].ifEmpty { "1" }.toInt(),
                newLeft = groups[NEW_COUNT].ifEmpty { "1" }.toInt(),
            )
        }
    }
}

/**
 * A file's text as lines for the numbered file view. A final line break does not add an empty last line,
 * and Windows line ends lose their `\r`.
 */
fun fileLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    return text.removeSuffix("\n").split('\n').map { it.removeSuffix("\r") }
}
