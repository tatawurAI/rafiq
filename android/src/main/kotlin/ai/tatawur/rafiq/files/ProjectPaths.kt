package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.api.DiffFile

/**
 * One step of the breadcrumb trail above a folder listing.
 *
 * @property name the folder's name, or empty for the project folder, which the screen names itself.
 * @property path the folder, relative to the project folder. Empty for the project folder.
 */
data class Crumb(
    val name: String,
    val path: String,
)

/** The trail from the project folder down to [path], the project folder first. */
fun crumbsOf(path: String): List<Crumb> {
    val parts = path.split('/').filter(String::isNotEmpty)
    val crumbs = ArrayList<Crumb>(parts.size + 1)
    crumbs += Crumb("", "")
    parts.forEachIndexed { index, name ->
        crumbs += Crumb(name, parts.subList(0, index + 1).joinToString("/"))
    }
    return crumbs
}

/** The path of [name] inside the folder at [folder]. */
fun childPath(
    folder: String,
    name: String,
): String = if (folder.isEmpty()) name else "$folder/$name"

/** The folder that holds [path], or null for the project folder itself. */
fun parentOf(path: String): String? {
    if (path.isEmpty()) return null
    val cut = path.lastIndexOf('/')
    return if (cut < 0) "" else path.substring(0, cut)
}

/** The last part of [path], for a title. */
fun nameOf(path: String): String = path.substringAfterLast('/')

/**
 * The changed file a tool card's [path] names. A relative path must match exactly, where the file is now or
 * where a renamed file was. An absolute path, as Claude Code reports one, matches the changed file it ends
 * with at a folder boundary, the longest such file when several do. Null when no changed file matches.
 */
fun matchChangedFile(
    path: String,
    changed: List<DiffFile>,
): DiffFile? {
    changed.firstOrNull { it.path == path || it.oldPath == path }?.let { return it }
    if (!path.startsWith("/")) return null
    return changed
        .filter { path.endsWith("/" + it.path) }
        .maxByOrNull { it.path.length }
}

/**
 * The file an edit tool card names, from its one-line summary, or null when the summary names none.
 *
 * Summaries are free text from the agent, such as `Edit: /srv/weather-app/src/Units.kt`,
 * `[test-writer] Write: src/UnitsTest.kt` or `src/Units.kt +48`. This takes the first word after any
 * subagent tag and tool name, and keeps it only when it looks like a path.
 */
fun editTarget(
    kind: ToolCallKind,
    summary: String,
): String? {
    if (kind != ToolCallKind.EDIT) return null
    val rest =
        summary
            .trim()
            .replace(SUBAGENT_TAG, "")
            .replace(TOOL_NAME, "")
            .trim()
    val word =
        rest
            .split(WHITESPACE)
            .firstOrNull()
            ?.trim('`', '"', '\'')
            ?.trimEnd(':', ',')
            .orEmpty()
    val looksLikePath = '/' in word || (word.contains('.') && !word.endsWith('.'))
    return word.takeIf { it.isNotEmpty() && looksLikePath && "://" !in it }
}

private val SUBAGENT_TAG = Regex("""^\[[^\]]*]\s*""")
private val TOOL_NAME = Regex("""^(Write|Edit|MultiEdit|NotebookEdit)(:\s*|\s+)""")
private val WHITESPACE = Regex("""\s+""")
