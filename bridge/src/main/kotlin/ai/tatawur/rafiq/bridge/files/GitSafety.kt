package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.projects.realPathOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * The checks the bridge makes on a repository before it lets git read it, and the config it gives git so the
 * repository cannot make git run a program. A repository that fails a check is refused, never repaired.
 */
internal object GitSafety {
    /**
     * Why the repository git found for [root] is refused, or null when it may be read.
     *
     * The repository must be the one a person would expect: its working tree is [root] or a folder above it,
     * its git folder is the `.git` folder at the top of that tree, and it borrows objects from nowhere. A `.git`
     * that is a symlink, or a `.git` file that sends git to another repository, is refused. A linked worktree
     * (`git worktree add`), whose `.git` file points into the main repository's `worktrees` folder, is allowed
     * when that folder points back at this `.git` file, as git itself writes it, and when both the main
     * repository's folder and its git folder, which is the whole repository when it is bare, pass
     * [allowsMainRepository]. The back-link alone proves nothing: whoever can write in this folder may be able to
     * write that link too. The main repository's folder is checked by the same rules as a session's
     * folder, so a worktree can only lead git into a repository the phone could open anyway.
     *
     * @param topLevel, gitDir, commonDir what `git rev-parse` reported, as absolute paths.
     * @param allowsMainRepository whether a folder, with symlinks followed, may be read as a project folder.
     */
    fun refusal(
        root: Path,
        topLevel: Path,
        gitDir: Path,
        commonDir: Path,
        allowsMainRepository: (Path) -> Boolean,
    ): String? {
        val top = realPathOrNull(topLevel)
        val git = realPathOrNull(gitDir)
        val common = realPathOrNull(commonDir)
        return when {
            top == null || git == null || common == null -> {
                "git reported a repository that is not there"
            }

            !root.startsWith(top) -> {
                "the repository's working tree does not hold the project folder"
            }

            Files.exists(common.resolve("objects/info/alternates"), LinkOption.NOFOLLOW_LINKS) -> {
                "the repository borrows objects from another folder"
            }

            else -> {
                dotGitRefusal(top.resolve(".git"), git, common, allowsMainRepository)
            }
        }
    }

    /** Why the working tree's [dotGit] does not lead to [git] and [common] the way git sets it up, or null. */
    private fun dotGitRefusal(
        dotGit: Path,
        git: Path,
        common: Path,
        allowsMainRepository: (Path) -> Boolean,
    ): String? =
        when {
            Files.isSymbolicLink(dotGit) -> {
                ".git is a symlink"
            }

            Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS) -> {
                "the git folder is not the .git folder of the working tree".takeIf { git != dotGit || common != dotGit }
            }

            Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS) -> {
                when {
                    !isLinkedWorktree(dotGit, git, common) -> {
                        "the .git file points at a repository that does not list this folder as a worktree"
                    }

                    !allowsMainRepository(common) || common.parent?.let(allowsMainRepository) != true -> {
                        "the worktree's main repository is in a folder the phone may not read"
                    }

                    else -> {
                        null
                    }
                }
            }

            else -> {
                ".git is neither a folder nor a file"
            }
        }

    /**
     * True when [gitDir] is `<commonDir>/worktrees/<name>` and its `gitdir` file names [dotGit]. A relative path
     * there is relative to [gitDir], as git writes it with `worktree.useRelativePaths`.
     */
    private fun isLinkedWorktree(
        dotGit: Path,
        gitDir: Path,
        commonDir: Path,
    ): Boolean {
        val back =
            try {
                gitDir.resolve(Files.readString(gitDir.resolve("gitdir")).trim())
            } catch (_: IOException) {
                null
            } catch (_: InvalidPathException) {
                null
            }
        return gitDir.parent == commonDir.resolve("worktrees") && back != null && realPathOrNull(back) == dotGit
    }

    /**
     * Why the config keys in [entries], as `scope` and `key` from `git config --list --show-scope --name-only`, are
     * refused, or null when they may stay. `core.worktree` moves the working tree, so it is refused wherever it is
     * set. An `include` in the repository's own config can pull config from anywhere, so it is refused there. One
     * in your own global config is yours, and is common, so it stays: the keys it brings are listed and neutralised
     * like any other.
     */
    fun configRefusal(entries: List<Pair<String, String>>): String? {
        val keys = entries.map { (scope, key) -> scope to key.lowercase() }
        return when {
            keys.any { (_, key) -> key == "core.worktree" } -> {
                "the config sets core.worktree"
            }

            keys.any { (scope, key) ->
                scope in REPOSITORY_SCOPES &&
                    (key.startsWith("include.") || key.startsWith("includeif."))
            } -> {
                "the repository's config includes other config files"
            }

            else -> {
                null
            }
        }
    }

    /**
     * Config for every git call, given through `GIT_CONFIG_COUNT`, `GIT_CONFIG_KEY_<n>` and `GIT_CONFIG_VALUE_<n>`.
     * These win over every config file, and unlike `-c` they keep a key whole, so a filter driver called `a=b` is
     * still named right. Besides the fixed settings, every command a key in [keys] could start is emptied: the
     * clean, smudge and process commands of each filter driver, which `git diff` runs to compare a working tree
     * file with the index, and each diff driver's command and textconv.
     */
    fun overrides(keys: Collection<String>): List<Pair<String, String>> {
        val emptied =
            keys.flatMap { key ->
                val lower = key.lowercase()
                when {
                    lower.startsWith("filter.") && FILTER_COMMANDS.any { lower.endsWith(".$it") } -> {
                        listOf(key to "", key.substringBeforeLast('.') + ".required" to "false")
                    }

                    lower.startsWith("diff.") && DIFF_COMMANDS.any { lower.endsWith(".$it") } -> {
                        listOf(key to "")
                    }

                    else -> {
                        emptyList()
                    }
                }
            }
        return FIXED + emptied.distinct()
    }

    /** Sets [overrides] in [environment], after every `GIT_` variable of the bridge's own is gone. */
    fun applyTo(
        environment: MutableMap<String, String>,
        overrides: List<Pair<String, String>>,
    ) {
        environment.keys.removeIf { it == "TMUX" || it.startsWith("RAFIQ_") || it.startsWith("GIT_") }
        environment["GIT_OPTIONAL_LOCKS"] = "0"
        environment["GIT_TERMINAL_PROMPT"] = "0"
        environment["GIT_PAGER"] = "cat"
        environment["GIT_CONFIG_COUNT"] = overrides.size.toString()
        overrides.forEachIndexed { index, (key, value) ->
            environment["GIT_CONFIG_KEY_$index"] = key
            environment["GIT_CONFIG_VALUE_$index"] = value
        }
    }

    private val REPOSITORY_SCOPES = setOf("local", "worktree")
    private val FILTER_COMMANDS = listOf("clean", "smudge", "process")
    private val DIFF_COMMANDS = listOf("command", "textconv")

    /** Settings for every call: no fsmonitor, hooks, external diff, SSH command, colour or quoted paths. */
    private val FIXED =
        listOf(
            "core.fsmonitor" to "false",
            "core.hooksPath" to "/dev/null",
            "core.sshCommand" to "",
            "diff.external" to "",
            "core.quotePath" to "false",
            "color.ui" to "false",
        )
}
