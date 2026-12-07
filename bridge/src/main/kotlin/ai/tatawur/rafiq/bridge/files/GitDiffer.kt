package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_BYTES
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_FILES
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `GET /git/diff`: what changed in a session's project folder, from git.
 *
 * git runs as a plain process with fixed arguments, never through a shell, in the project folder. A repository's
 * own config must not be able to run a program when the bridge looks at it, so every call turns off what could:
 * external diff programs (`--no-ext-diff`), textconv filters (`--no-textconv`), the fsmonitor hook
 * (`core.fsmonitor=false`), and the clean, smudge and process commands of every filter driver in the config, which
 * git would otherwise run to compare a file in the working tree with the index. Submodules are ignored, because
 * git would look inside them with their own config. Colour, pagers and prompts are off, `GIT_` variables from the
 * bridge's environment are dropped so they cannot point git elsewhere, and git takes no optional locks, so looking
 * never writes the index.
 *
 * Every path is relative to the project folder, and only changes inside it are shown (`--relative`), also when the
 * folder is part of a larger repository.
 *
 * @param home your home folder, which is never served as a project folder.
 * @param git the git program, as the command that starts it.
 * @param callTimeout how long one git call may run before it is killed.
 * @param ioDispatcher runs git.
 */
class GitDiffer(
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val git: List<String> = listOf("git"),
    private val callTimeout: Duration = 10.seconds,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * The changes in [scope] in the folder at [projectPath]. With [path], relative to it, the patch is for that one
     * file. The file list always covers the whole scope.
     */
    suspend fun diff(
        projectPath: String,
        scope: DiffScope,
        path: String?,
    ): GitDiff =
        withContext(ioDispatcher) {
            val project = ProjectFolder.of(projectPath, home)
            // A deleted file is not on disk, so the path is checked without following links. git never follows
            // them either: it reads its index and the working tree by path.
            val only = path?.let(project::request)
            if (only != null && SecretNames.isWithheld(only.name)) {
                throw SessionException.Forbidden(
                    FileErrorCodes.WITHHELD,
                    "Rafiq does not show changes to files that usually hold secrets, such as .env.",
                )
            }
            Run(project.root).diff(scope, only?.relative?.takeIf { it.isNotEmpty() })
        }

    /** One request's git calls, which share the filter overrides read from the repository's config. */
    private inner class Run(
        private val root: Path,
    ) {
        private var overrides: List<String> = emptyList()

        fun diff(
            scope: DiffScope,
            only: String?,
        ): GitDiff {
            requireRepository()
            overrides = filterOverrides()
            val range = range(scope)
            val listing = git(listOf("diff", "--raw", "--numstat", "-z") + DIFF_SAFETY + range + "--" + ".", LIST_BYTES)
            val changes = DiffRecords(nulSeparated(listing)).files()
            val pathspec = only?.let { listOf(":(literal)$it") } ?: (listOf(".") + SecretNames.gitExcludes())
            val patchArgs = listOf("diff", "--patch", "--src-prefix=a/", "--dst-prefix=b/") + DIFF_SAFETY + range
            val patch = git(patchArgs + "--" + pathspec, MAX_DIFF_BYTES + 1)
            val untracked =
                if (scope == DiffScope.STAGED) {
                    null
                } else {
                    git(listOf("ls-files", "--others", "--exclude-standard", "-z", "--", "."), LIST_BYTES)
                }
            val untrackedNames = untracked?.let(::nulSeparated).orEmpty().filter { it.isNotEmpty() }
            return GitDiff(
                scope = scope,
                files = changes.take(MAX_DIFF_FILES),
                filesTruncated = listing.overflowed || changes.size > MAX_DIFF_FILES,
                patch = patch.out.copyOf(cutPoint(patch.out, MAX_DIFF_BYTES)).toString(Charsets.UTF_8),
                truncated = patch.overflowed,
                untracked = untrackedNames.take(MAX_DIFF_FILES),
                untrackedTruncated = untracked?.overflowed == true || untrackedNames.size > MAX_DIFF_FILES,
            )
        }

        private fun requireRepository() {
            val answer = git(listOf("rev-parse", "--is-inside-work-tree"), SMALL_BYTES, okExits = 0..Int.MAX_VALUE)
            if (answer.exit != 0 || answer.text().trim() != "true") {
                throw notARepo("The session's project folder is not in a git repository.")
            }
        }

        /** `-c` options that empty the commands of every filter driver the config defines, in any scope. */
        private fun filterOverrides(): List<String> {
            val listed = git(listOf("config", "--name-only", "--get-regexp", "^filter\\."), LIST_BYTES, okExits = 0..1)
            return listed
                .text()
                .lineSequence()
                .filter { it.startsWith("filter.") && it.count { char -> char == '.' } >= 2 }
                .map { it.removePrefix("filter.").substringBeforeLast('.') }
                .distinct()
                .flatMap { driver ->
                    listOf(
                        "clean=",
                        "smudge=",
                        "process=",
                        "required=false",
                    ).flatMap { listOf("-c", "filter.$driver.$it") }
                }.toList()
        }

        /** The revision arguments of [scope]. A repository with no commit yet is compared with the empty tree. */
        private fun range(scope: DiffScope): List<String> =
            when (scope) {
                DiffScope.STAGED -> listOf("--cached")
                DiffScope.UNSTAGED -> emptyList()
                DiffScope.HEAD, DiffScope.UNKNOWN -> listOf(headOrEmptyTree())
            }

        private fun headOrEmptyTree(): String {
            val head = git(listOf("rev-parse", "--verify", "-q", "HEAD^{commit}"), SMALL_BYTES, okExits = 0..1)
            if (head.exit == 0) return "HEAD"
            // The hash of an empty tree depends on the repository's hash function, so git computes it.
            return git(listOf("hash-object", "-t", "tree", "--stdin"), SMALL_BYTES).text().trim()
        }

        private fun git(
            args: List<String>,
            maxOutBytes: Int,
            okExits: IntRange = 0..0,
        ): ProcessOutcome.Finished =
            when (val outcome = exec(args, maxOutBytes)) {
                ProcessOutcome.NotStarted -> {
                    throw notARepo("git is not installed on your server.")
                }

                ProcessOutcome.TimedOut -> {
                    throw gitFailed("git took too long to answer.")
                }

                is ProcessOutcome.Finished -> {
                    if (!outcome.overflowed && outcome.exit !in okExits) {
                        throw gitFailed("git failed: ${outcome.err.lineSequence().firstOrNull().orEmpty()}")
                    }
                    outcome
                }
            }

        private fun exec(
            args: List<String>,
            maxOutBytes: Int,
        ): ProcessOutcome =
            runCapped(
                command = this@GitDiffer.git + listOf("-C", root.toString()) + GLOBAL_SAFETY + overrides + args,
                directory = root,
                maxOutBytes = maxOutBytes,
                timeout = callTimeout,
                environment = ::gitEnvironment,
            )
    }

    private companion object {
        /** Options before the git command, for every call. */
        val GLOBAL_SAFETY =
            listOf(
                "--no-pager",
                "-c",
                "core.fsmonitor=false",
                "-c",
                "core.quotePath=false",
                "-c",
                "color.ui=false",
            )

        /** Options of every `git diff`. */
        val DIFF_SAFETY =
            listOf(
                "--no-ext-diff",
                "--no-textconv",
                "--no-color",
                "--relative",
                "--find-renames",
                "--ignore-submodules=all",
            )

        /** Output cap for file lists. */
        const val LIST_BYTES = 4 * 1024 * 1024

        /** Output cap for one-line answers. */
        const val SMALL_BYTES = 4 * 1024
    }
}

/**
 * The environment git gets: the bridge's own without the `RAFIQ_` variables, the device token among them, without
 * `TMUX`, and without any `GIT_` variable that could send git to another repository or config.
 */
private fun gitEnvironment(environment: MutableMap<String, String>) {
    environment.keys.removeIf { it == "TMUX" || it.startsWith("RAFIQ_") || it.startsWith("GIT_") }
    environment["GIT_OPTIONAL_LOCKS"] = "0"
    environment["GIT_TERMINAL_PROMPT"] = "0"
    environment["GIT_PAGER"] = "cat"
}

private fun ProcessOutcome.Finished.text(): String = out.toString(Charsets.UTF_8)

/** The tokens of a `-z` output. When the output was cut, the last one may be cut too, so it is dropped. */
private fun nulSeparated(outcome: ProcessOutcome.Finished): List<String> {
    val tokens = outcome.text().split('\u0000')
    return if (outcome.overflowed) tokens.dropLast(1) else tokens
}

private fun notARepo(message: String) = SessionException.Conflict(FileErrorCodes.NOT_A_REPO, message)

private fun gitFailed(message: String) = SessionException.Conflict(FileErrorCodes.GIT_FAILED, message)
