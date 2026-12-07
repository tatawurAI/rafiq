package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_BYTES
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_FILES
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `GET /git/diff`: what changed in a session's project folder, from git.
 *
 * git runs as a plain process with fixed arguments, never through a shell, as `git -C <project folder>`, from the
 * absolute path [git] found at start-up. Before any diff, the bridge asks git which repository it found and checks
 * it with [GitSafety]: the working tree must hold the project folder, the git folder must be that tree's own
 * `.git` (or a worktree the main repository lists), and nothing may send git to another folder. Then it lists the
 * config keys and gives git overrides, through the environment, that empty every command the config could start.
 * Every diff also passes `--no-ext-diff --no-textconv`. Submodules are ignored, because git would look inside them
 * with their own config. `GIT_` and `RAFIQ_` variables from the bridge's environment are dropped, and git takes no
 * optional locks, so looking never writes the index.
 *
 * The bridge does not set `GIT_CEILING_DIRECTORIES`. A project folder inside a larger repository must find that
 * repository above it, and the checks above stand in for a ceiling: a repository found above is accepted only when
 * its working tree holds the folder and its git folder is that tree's own `.git`.
 *
 * Every path is relative to the project folder, and only changes inside it are shown (`--relative`).
 *
 * @param scope which session folders may be read.
 * @param git the git program, or null when git is not installed. It is checked once, here: one that is older
 *   than 2.31 or ignores the overrides is not run, diffs answer [FileErrorCodes.NOT_A_REPO], and the bridge logs
 *   why. Listing and reading files do not need git.
 * At most [maxRunning] diffs run at once. One more is refused at once with [FileErrorCodes.READ_TIMED_OUT], the
 * answer a file read gets when every reader is busy, so your phone says to try again. A request that is dropped
 * kills its git, with every process git started, so nothing keeps running for nobody.
 *
 * @param callTimeout how long one git call may run before it is killed.
 * @param ioDispatcher runs git.
 * @param maxRunning how many diffs may run at once.
 */
class GitDiffer(
    private val scope: FileScope = FileScope(),
    private val git: Path? = findGit(),
    private val callTimeout: Duration = 10.seconds,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    maxRunning: Int = MAX_RUNNING,
) {
    private val running = Semaphore(maxRunning)

    private val program: Path? =
        if (git == null) {
            log.warn(NO_GIT)
            null
        } else {
            checkedGit(git)
        }

    /** [candidate] when it passed [gitProblem], else null, with the reason in the log. */
    private fun checkedGit(candidate: Path): Path? {
        val problem = gitProblem(candidate, callTimeout) ?: return candidate
        log.warn(
            "The bridge shows no diffs: {}. Install git {}.{} or newer.",
            problem,
            MIN_GIT_VERSION.first,
            MIN_GIT_VERSION.second,
        )
        return null
    }

    /**
     * The changes in [scope] in the folder at [projectPath]. With [path], relative to it, the patch is limited to
     * that file or folder. The file list always covers the whole scope.
     */
    suspend fun diff(
        projectPath: String,
        scope: DiffScope,
        path: String?,
    ): GitDiff {
        if (!running.tryAcquire()) {
            throw SessionException.Conflict(
                FileErrorCodes.READ_TIMED_OUT,
                "Your server is already working out other diffs. Try again in a moment.",
            )
        }
        try {
            val group = ProcessGroup()
            return coroutineScope {
                // Cancelling the request kills git at once. The blocking work below then ends on its own, and the
                // slot is released only when git is gone.
                val killer =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            group.killAll()
                        }
                    }
                try {
                    withContext(ioDispatcher) { diffNow(projectPath, scope, path, group) }
                } catch (failure: SessionException) {
                    // A git killed because the request was dropped looks like a failed git. It was a cancellation.
                    ensureActive()
                    throw failure
                } finally {
                    killer.cancel()
                }
            }
        } finally {
            running.release()
        }
    }

    private fun diffNow(
        projectPath: String,
        scope: DiffScope,
        path: String?,
        group: ProcessGroup,
    ): GitDiff {
        val project = this@GitDiffer.scope.folder(projectPath)
        // A deleted file is not on disk, so the path is checked without following links. git never follows
        // them either: it reads its index and the working tree by path.
        val only = path?.let(project::request)
        if (only != null && SecretNames.isWithheld(only.name)) {
            throw SessionException.Forbidden(
                FileErrorCodes.WITHHELD,
                "Rafiq does not show changes to files that usually hold secrets, such as .env.",
            )
        }
        val runnable =
            program ?: throw notARepo("git on your server is missing or older than 2.31, so Rafiq shows no diffs.")
        return Run(runnable, project.root, group).diff(scope, only?.relative?.takeIf { it.isNotEmpty() })
    }

    /** One request's git calls, which share the overrides read from the repository's config. */
    private inner class Run(
        private val program: Path,
        private val root: Path,
        private val group: ProcessGroup,
    ) {
        private var overrides = GitSafety.overrides(emptyList())

        fun diff(
            scope: DiffScope,
            only: String?,
        ): GitDiff {
            checkRepository()
            checkConfig()
            val range = range(scope)
            val listing = git(listOf("diff", "--raw", "--numstat", "-z") + DIFF_SAFETY + range + "--" + ".", LIST_BYTES)
            val changes = DiffRecords(nulSeparated(listing)).files()
            // The secret excludes always apply, also when [only] names a folder that holds such a file.
            val pathspec = listOf(only?.let { ":(literal)$it" } ?: ".") + SecretNames.gitExcludes()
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

        /** Asks git which repository it found, and refuses one that reaches outside the project's tree. */
        private fun checkRepository() {
            val args = listOf("rev-parse", "--path-format=absolute", "--show-toplevel", "--git-dir", "--git-common-dir")
            val answer = git(args, SMALL_BYTES, okExits = 0..Int.MAX_VALUE)
            val lines = answer.text().lines().filter { it.isNotEmpty() }
            if (answer.exit != 0 || lines.size != REV_PARSE_LINES) {
                throw notARepo("The session's project folder is not in a git repository.")
            }
            val (top, gitDir, common) = lines.map(::pathOrNull)
            val refusal =
                if (top == null || gitDir == null || common == null) {
                    "git reported a path that is not valid"
                } else {
                    GitSafety.refusal(root, top, gitDir, common, this@GitDiffer.scope::allows)
                }
            if (refusal != null) refuse(refusal)
        }

        /** Refuses config that moves or extends the repository, and empties every command the config names. */
        private fun checkConfig() {
            val listed =
                git(listOf("config", "-z", "--list", "--show-scope", "--name-only"), LIST_BYTES, okExits = 0..1)
            if (listed.overflowed) refuse("the config is too large to check")
            val entries =
                nulSeparated(listed).filter { it.isNotEmpty() }.chunked(2).filter { it.size == 2 }.map {
                    it[0] to
                        it[1]
                }
            GitSafety.configRefusal(entries)?.let(::refuse)
            overrides = GitSafety.overrides(entries.map { it.second })
        }

        private fun refuse(reason: String): Nothing {
            log.warn("Refused git diff in a session's project folder: {}", reason)
            throw gitFailed(
                "Rafiq does not read this repository, because it is set up to reach outside the project folder.",
            )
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
            when (
                val outcome =
                    runCapped(
                        command = listOf(program.toString(), "--no-pager", "-C", root.toString()) + args,
                        directory = root,
                        maxOutBytes = maxOutBytes,
                        timeout = callTimeout,
                        group = group,
                        environment = { GitSafety.applyTo(it, overrides) },
                    )
            ) {
                ProcessOutcome.NotStarted -> {
                    throw notARepo("git is not installed on your server.")
                }

                ProcessOutcome.TimedOut -> {
                    throw gitFailed("git took too long to answer.")
                }

                is ProcessOutcome.Finished -> {
                    if (!outcome.overflowed && outcome.exit !in okExits) {
                        // git's own words can name folders on your server, so they go to the log, not the phone.
                        log.warn("git {} failed: {}", args.firstOrNull(), outcome.err.lineSequence().firstOrNull())
                        throw gitFailed("git could not read the repository. The bridge's log has the details.")
                    }
                    outcome
                }
            }
    }

    private companion object {
        val log = LoggerFactory.getLogger(GitDiffer::class.java)

        const val NO_GIT = "git was not found in PATH, so the bridge shows no diffs."

        /** Diffs that may run at once. */
        const val MAX_RUNNING = 3

        /** `--show-toplevel`, `--git-dir` and `--git-common-dir`. */
        const val REV_PARSE_LINES = 3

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

private fun ProcessOutcome.Finished.text(): String = out.toString(Charsets.UTF_8)

/** The tokens of a `-z` output. When the output was cut, the last one may be cut too, so it is dropped. */
private fun nulSeparated(outcome: ProcessOutcome.Finished): List<String> {
    val tokens = outcome.text().split('\u0000')
    return if (outcome.overflowed) tokens.dropLast(1) else tokens
}

private fun pathOrNull(text: String): Path? =
    try {
        Path.of(text).takeIf { it.isAbsolute }
    } catch (_: InvalidPathException) {
        null
    }

private fun notARepo(message: String) = SessionException.Conflict(FileErrorCodes.NOT_A_REPO, message)

private fun gitFailed(message: String) = SessionException.Conflict(FileErrorCodes.GIT_FAILED, message)
