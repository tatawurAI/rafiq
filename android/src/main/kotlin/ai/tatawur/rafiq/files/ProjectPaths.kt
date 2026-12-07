package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.api.DiffFile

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
 * True when [path] is a plain path inside the project folder: not absolute, not from your home folder, no
 * drive letter or backslash, and no empty, `.` or `..` part. Only such a path is ever sent to your server.
 */
fun isProjectRelative(path: String): Boolean {
    val rooted = path.startsWith("/") || path.startsWith("~") || DRIVE.containsMatchIn(path)
    return !rooted && '\\' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
}

/**
 * The changed file a tool card's [path] names. A relative path must match exactly, where the file is now or
 * where a renamed file was. An absolute path, as Claude Code reports one, matches the changed file it ends
 * with at a folder boundary, now or before a rename, the longest such match when several do. Null when no
 * changed file matches.
 */
fun matchChangedFile(
    path: String,
    changed: List<DiffFile>,
): DiffFile? =
    changed.firstOrNull { it.path == path || it.oldPath == path }
        ?: changed
            .takeIf { path.startsWith("/") }
            ?.mapNotNull { file ->
                listOfNotNull(file.path, file.oldPath)
                    .filter { path.endsWith("/$it") }
                    .maxOfOrNull { it.length }
                    ?.let { file to it }
            }?.maxByOrNull { it.second }
            ?.first

/**
 * The file an edit tool card names, from its one-line summary, or null when the summary names none.
 *
 * Summaries are free text from the agent, such as `Edit: /srv/weather-app/src/Units.kt`,
 * `[test-writer] Write: src/my file.kt` or `src/Units.kt +48`. This drops any subagent tag, tool name and
 * trailing line counts, and keeps the rest when it is a clean path: project-relative, or absolute with the
 * same rules after its leading `/`. Without a `/` it needs a known file extension, so a phrase such as
 * `v1.2 notes` is never taken for a file.
 */
fun editTarget(
    kind: ToolCallKind,
    summary: String,
): String? {
    if (kind != ToolCallKind.EDIT) return null
    val candidate =
        summary
            .trim()
            .replace(SUBAGENT_TAG, "")
            .replace(TOOL_NAME, "")
            .replace(LINE_COUNTS, "")
            .trim()
            .trim('`', '"', '\'')
    val clean = isProjectRelative(candidate) || (candidate.startsWith("/") && isProjectRelative(candidate.drop(1)))
    val looksLikeFile = '/' in candidate || candidate.substringAfterLast('.', "").lowercase() in FILE_EXTENSIONS
    return candidate.takeIf { clean && looksLikeFile && '\n' !in it && "://" !in it }
}

private val DRIVE = Regex("""^[A-Za-z]:""")
private val SUBAGENT_TAG = Regex("""^\[[^\]]*]\s*""")
private val TOOL_NAME = Regex("""^(Write|Edit|MultiEdit|NotebookEdit)(:\s*|\s+)""")
private val LINE_COUNTS = Regex("""(\s+[+-]\d+)+$""")

// Extensions that make a bare word, with no folder, read as a file name.
private val FILE_EXTENSIONS =
    setOf(
        "kt",
        "kts",
        "java",
        "gradle",
        "xml",
        "json",
        "yml",
        "yaml",
        "toml",
        "properties",
        "md",
        "txt",
        "rst",
        "js",
        "jsx",
        "ts",
        "tsx",
        "mjs",
        "cjs",
        "css",
        "scss",
        "html",
        "vue",
        "svelte",
        "py",
        "rb",
        "go",
        "rs",
        "c",
        "h",
        "cc",
        "cpp",
        "hpp",
        "cs",
        "swift",
        "m",
        "php",
        "sh",
        "bash",
        "zsh",
        "sql",
        "proto",
        "lock",
        "cfg",
        "ini",
        "conf",
        "env",
        "ipynb",
        "dart",
        "lua",
        "ex",
        "exs",
        "scala",
        "tf",
    )
