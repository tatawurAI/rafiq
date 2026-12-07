package ai.tatawur.rafiq.bridge.files

import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration

/**
 * The git program, found once when the bridge starts: the first `git` in [pathVariable] that is an executable
 * file. Empty and relative entries are skipped, so a `.` in `PATH` cannot make the bridge run a `git` that a
 * project folder holds. Null when there is none.
 */
fun findGit(pathVariable: String? = System.getenv("PATH")): Path? =
    pathVariable
        .orEmpty()
        .split(File.pathSeparatorChar)
        .asSequence()
        .mapNotNull { entry ->
            try {
                Path.of(entry).takeIf { entry.isNotEmpty() && it.isAbsolute }?.resolve("git")
            } catch (_: InvalidPathException) {
                null
            }
        }.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

/** The oldest git the bridge runs: 2.31 added `GIT_CONFIG_COUNT`, which carries every override. */
internal val MIN_GIT_VERSION = 2 to 31

/**
 * Why [git] cannot be trusted with a repository, or null when it can. Checked once, when the bridge starts.
 *
 * git older than [MIN_GIT_VERSION] ignores `GIT_CONFIG_COUNT`, so the overrides that keep a repository's config
 * from running commands would be dropped without a word. The version is read, and then the overrides are tried:
 * with them set, `git config --get core.fsmonitor` must print `false`.
 */
internal fun gitProblem(
    git: Path,
    timeout: Duration,
): String? {
    val folder = Path.of(System.getProperty("java.io.tmpdir"))

    fun run(vararg args: String): String? =
        (
            runCapped(listOf(git.toString()) + args, folder, SMALL_OUTPUT_BYTES, timeout) {
                GitSafety.applyTo(it, GitSafety.overrides(emptyList()))
            } as? ProcessOutcome.Finished
        )?.takeIf { it.exit == 0 }
            ?.out
            ?.toString(Charsets.UTF_8)
            ?.trim()
    val version =
        run("--version")?.let { VERSION.find(it) }?.destructured?.let { (major, minor) ->
            // The digits can still overflow an Int; such a version is as unreadable as none.
            major.toIntOrNull()?.let { m -> minor.toIntOrNull()?.let { m to it } }
        }
    return when {
        version == null -> {
            "git does not report a version Rafiq can read"
        }

        compareValuesBy(version, MIN_GIT_VERSION, { it.first }, { it.second }) < 0 -> {
            "git ${version.first}.${version.second} is older than ${MIN_GIT_VERSION.first}.${MIN_GIT_VERSION.second}"
        }

        run("config", "--get", "core.fsmonitor") != "false" -> {
            "git ignores the config overrides Rafiq gives it"
        }

        else -> {
            null
        }
    }
}

private val VERSION = Regex("""git version (\d+)\.(\d+)""")
private const val SMALL_OUTPUT_BYTES = 4096
