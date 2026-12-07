package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.DiffFile

/**
 * The changed files in the output of `git diff --raw --numstat -z`, split at its zero bytes into [tokens]: first
 * one raw record per file, which says how it changed, then one numstat record per file, which gives its line
 * counts. Output that was cut short gives the files it fully describes.
 */
internal class DiffRecords(
    private val tokens: List<String>,
) {
    private var index = 0
    private val changes = LinkedHashMap<String, DiffFile>()
    private val counts = HashMap<String, Pair<Int?, Int?>>()

    /** Every changed file, in git's order, with its line counts and whether it is withheld. */
    fun files(): List<DiffFile> {
        while (index < tokens.size) {
            val token = tokens[index++]
            when {
                token.isEmpty() -> Unit
                token.startsWith(":") -> readRaw(status = token.substringAfterLast(' '))
                else -> readNumstat(token)
            }
        }
        return changes.values.map(::withCounts)
    }

    /** `:<modes> <hashes> <status>`, then the path, or for a rename or copy the old and the new path. */
    private fun readRaw(status: String) {
        val twoPaths = status.startsWith("R") || status.startsWith("C")
        val first = next() ?: return
        val path = if (twoPaths) next() ?: return else first
        changes[path] = DiffFile(path, oldPath = first.takeIf { status.startsWith("R") }, change = changeOf(status))
    }

    /** `<added>\t<deleted>\t<path>`, or with an empty path for a rename, then the old and the new path. */
    private fun readNumstat(token: String) {
        val parts = token.split('\t', limit = NUMSTAT_FIELDS)
        val inline = parts.getOrNull(2).orEmpty()
        val path = if (inline.isNotEmpty()) inline else next().let { next() }
        // A binary file has "-" for both counts, which leaves them null.
        if (path != null) counts[path] = parts[0].toIntOrNull() to parts.getOrNull(1)?.toIntOrNull()
    }

    private fun next(): String? = tokens.getOrNull(index++)

    private fun withCounts(file: DiffFile): DiffFile {
        val counted = counts[file.path]
        val withheld = isWithheldPath(file.path) || file.oldPath?.let(::isWithheldPath) == true
        return file.copy(
            additions = counted?.first,
            deletions = counted?.second,
            binary = counted != null && counted.first == null,
            withheld = withheld,
        )
    }

    private companion object {
        const val NUMSTAT_FIELDS = 3

        fun isWithheldPath(path: String): Boolean = SecretNames.isWithheld(path.substringAfterLast('/'))

        fun changeOf(status: String): FileChangeKind =
            when (status.firstOrNull()) {
                'A', 'C' -> FileChangeKind.ADDED
                'M', 'T' -> FileChangeKind.MODIFIED
                'D' -> FileChangeKind.DELETED
                'R' -> FileChangeKind.RENAMED
                else -> FileChangeKind.UNKNOWN
            }
    }
}
