package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.files.FileScope
import ai.tatawur.rafiq.bridge.files.GitDiffer
import ai.tatawur.rafiq.bridge.files.findGit
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `GET /git/diff` against repositories built to make git read elsewhere or run a command. */
@Timeout(120)
class GitDiffHardeningTest {
    @TempDir
    lateinit var dir: Path

    private val opened = mutableListOf<BridgeFixture>()
    private val home: Path by lazy { Files.createDirectories(dir.resolve("home")) }
    private val project: Path by lazy { Files.createDirectories(home.resolve("code/weather-app")) }

    @AfterEach
    fun closeFixtures() = opened.forEach(BridgeFixture::close)

    private suspend fun HttpClient.diff(path: String? = null): HttpResponse =
        get("/git/diff") {
            parameter("session", FILES_SESSION)
            path?.let { parameter("path", it) }
        }

    private suspend fun HttpResponse.patch() = protocolJson.decodeFromString(GitDiff.serializer(), bodyAsText()).patch

    private fun committed(vararg files: Pair<String, String>) {
        git(project, "init", "-q", "-b", "main")
        files.forEach { (name, text) -> write(project, name, text) }
        git(project, "add", "-A")
        git(project, "commit", "-q", "-m", "Start")
    }

    @Test
    fun a_folder_path_still_leaves_secrets_out_of_the_patch() =
        testApplication {
            committed("sub/.env" to "API_KEY=first\n", "sub/ok.txt" to "a\n")
            write(project, "sub/.env", "API_KEY=PLACEHOLDER_LEAK\n")
            write(project, "sub/ok.txt", "b\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val folder = http.diff(path = "sub")

            assertEquals(HttpStatusCode.OK, folder.status)
            assertTrue("+b" in folder.patch())
            assertFalse("PLACEHOLDER_LEAK" in folder.bodyAsText())
        }

    @Test
    fun a_rename_onto_a_withheld_name_keeps_the_new_contents_out() =
        testApplication {
            committed("config.txt" to "harmless\n")
            git(project, "mv", "config.txt", ".env")
            write(project, ".env", "harmless\nAPI_KEY=PLACEHOLDER_LEAK\n")
            git(project, "add", "-A")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val all = http.diff()

            assertEquals(HttpStatusCode.OK, all.status)
            assertFalse("PLACEHOLDER_LEAK" in all.bodyAsText())
        }

    @Test
    fun filter_drivers_with_odd_names_never_run() =
        testApplication {
            val drivers = listOf("a=b", "a.b", "a\"b", "a b")
            committed("a.txt" to "a\n", *drivers.indices.map { "f$it.txt" to "old $it\n" }.toTypedArray())
            val ran = Files.createDirectories(dir.resolve("ran"))
            // Set up after the commit, so the test's own git never meets these drivers.
            drivers.forEachIndexed { index, driver ->
                git(project, "config", "filter.$driver.clean", "touch $ran/clean-$index; cat")
                git(project, "config", "filter.$driver.process", "touch $ran/process-$index")
            }
            val attributes =
                drivers.mapIndexed { index, driver ->
                    "f$index.txt filter=${driver.replace(" ", "\\ ").replace("\"", "\\\"")}"
                }
            write(project, ".gitattributes", "a.txt filter=a=b\n" + attributes.joinToString("\n") + "\n")
            drivers.indices.forEach { write(project, "f$it.txt", "new $it\n") }
            write(project, "a.txt", "changed\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val answer = http.diff()

            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            assertEquals(emptyList(), Files.list(ran).use { it.toList() }.map { it.fileName.toString() })
        }

    @Test
    fun a_git_file_that_points_at_another_repository_is_refused() =
        testApplication {
            val other = Files.createDirectories(dir.resolve("other"))
            git(other, "init", "-q", "-b", "main")
            write(other, "design.md", "OTHER_REPO_CONTENT\n")
            git(other, "add", "-A")
            git(other, "commit", "-q", "-m", "x")
            write(project, ".git", "gitdir: ${other.resolve(".git")}\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val answer = http.diff()

            assertRefused(answer)
            assertFalse("OTHER_REPO_CONTENT" in answer.bodyAsText())
        }

    /** A refusal is git_failed, and says nothing about where folders are on your server. */
    private suspend fun assertRefused(answer: HttpResponse) {
        assertEquals(HttpStatusCode.Conflict, answer.status, answer.bodyAsText())
        assertEquals(FileErrorCodes.GIT_FAILED, answer.errorCode())
        assertFalse(dir.toString() in answer.bodyAsText() || dir.toRealPath().toString() in answer.bodyAsText())
    }

    private fun otherRepository(): Path {
        val other = Files.createDirectories(dir.resolve("other"))
        git(other, "init", "-q", "-b", "main")
        write(other, "design.md", "OTHER_REPO_CONTENT\n")
        git(other, "add", "-A")
        git(other, "commit", "-q", "-m", "x")
        return other
    }

    @Test
    fun what_git_says_when_it_fails_stays_in_the_log() =
        testApplication {
            committed("a.txt" to "a\n")
            val realGit = checkNotNull(findGit())
            // Answers the start-up check and the repository check like git, then fails the way git does, naming the
            // folder it is in.
            val failing =
                write(
                    dir,
                    "bin/failing-git",
                    "#!/bin/sh\ncase \"$*\" in --version|\"config --get core.fsmonitor\"|*rev-parse*)\n" +
                        "exec \"$realGit\" \"$@\";; esac\n" +
                        "echo \"fatal: cannot read ${"$"}PWD/.git/config\" >&2\nexit 128\n",
                )
            Files.setPosixFilePermissions(failing, PosixFilePermissions.fromString("rwx------"))
            val differ = GitDiffer(FileScope(home, listOf(home)), git = failing)
            val http = startFileBridge(dir.resolve("data"), project, home, opened, differ = differ)

            assertRefused(http.diff())
        }

    @Test
    fun a_git_folder_that_is_a_symlink_is_refused() =
        testApplication {
            val other = otherRepository()
            Files.createSymbolicLink(project.resolve(".git"), other.resolve(".git"))
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            assertRefused(http.diff())
        }

    @Test
    fun borrowed_objects_a_moved_work_tree_and_included_config_are_refused() =
        testApplication {
            val other = otherRepository()
            committed("a.txt" to "a\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)
            assertEquals(HttpStatusCode.OK, http.diff().status)

            write(project, ".git/objects/info/alternates", "${other.resolve(".git/objects")}\n")
            assertRefused(http.diff())
            Files.delete(project.resolve(".git/objects/info/alternates"))

            git(project, "config", "core.worktree", other.toString())
            assertRefused(http.diff())
            git(project, "config", "--unset", "core.worktree")

            write(dir, "extra.gitconfig", "[core]\n\tabbrev = 12\n")
            git(project, "config", "include.path", dir.resolve("extra.gitconfig").toString())
            assertRefused(http.diff())
            git(project, "config", "--unset", "include.path")

            git(project, "config", "includeIf.gitdir:/.path", dir.resolve("extra.gitconfig").toString())
            assertRefused(http.diff())
        }

    @Test
    fun a_linked_worktree_is_read() =
        testApplication {
            val main = Files.createDirectories(home.resolve("code/main-repo"))
            git(main, "init", "-q", "-b", "main")
            write(main, "README.md", "# Weather\n")
            git(main, "add", "-A")
            git(main, "commit", "-q", "-m", "Start")
            val worktree = home.resolve("code/weather-app-feature")
            git(main, "worktree", "add", "-q", "-b", "feature", worktree.toString())
            write(worktree, "README.md", "# Weather, changed\n")
            val linked = startFileBridge(dir.resolve("data"), worktree, home, opened)

            val diff = linked.diff()
            assertEquals(HttpStatusCode.OK, diff.status, diff.bodyAsText())
            assertTrue("+# Weather, changed" in diff.patch())
        }

    @Test
    fun a_git_file_that_claims_another_folders_worktree_is_refused() =
        testApplication {
            val main = Files.createDirectories(home.resolve("code/main-repo"))
            git(main, "init", "-q", "-b", "main")
            write(main, "README.md", "OTHER_REPO_CONTENT\n")
            git(main, "add", "-A")
            git(main, "commit", "-q", "-m", "Start")
            git(main, "worktree", "add", "-q", "-b", "feature", home.resolve("code/feature").toString())
            // The entry in main-repo points back at code/feature, not at this project folder.
            write(project, ".git", "gitdir: ${main.resolve(".git/worktrees/feature")}\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val answer = http.diff()

            assertRefused(answer)
            assertFalse("OTHER_REPO_CONTENT" in answer.bodyAsText())
        }

    @Test
    fun a_forged_worktree_entry_in_a_repository_outside_the_roots_is_refused() =
        testApplication {
            val other = Files.createDirectories(dir.resolve("other"))
            git(other, "init", "-q", "-b", "main")
            write(other, "design.md", "OTHER_REPO_CONTENT\n")
            git(other, "add", "-A")
            git(other, "commit", "-q", "-m", "x")
            val real = dir.resolve("realwt")
            git(other, "worktree", "add", "-q", real.toString(), "-b", "b2")
            // A complete worktree entry, written by hand, whose back-link names this project.
            val admin = Files.createDirectories(other.resolve(".git/worktrees/forged"))
            for (name in listOf("HEAD", "commondir")) {
                Files.copy(other.resolve(".git/worktrees/realwt/$name"), admin.resolve(name))
            }
            Files.writeString(admin.resolve("gitdir"), project.toRealPath().resolve(".git").toString() + "\n")
            write(project, ".git", "gitdir: ${admin.toRealPath()}\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val answer = http.diff()

            assertRefused(answer)
            assertFalse("OTHER_REPO_CONTENT" in answer.bodyAsText())
        }

    @Test
    fun a_worktree_made_with_relative_paths_is_read() =
        testApplication {
            val main = Files.createDirectories(home.resolve("code/main-repo"))
            git(main, "init", "-q", "-b", "main")
            write(main, "README.md", "# Weather\n")
            git(main, "add", "-A")
            git(main, "commit", "-q", "-m", "Start")
            val worktree = home.resolve("code/weather-app-relative")
            git(main, "worktree", "add", "-q", "--relative-paths", "-b", "relative", worktree.toString())
            assertFalse(Files.readString(worktree.resolve(".git")).contains(dir.toRealPath().toString()))
            write(worktree, "README.md", "# Weather, relative\n")
            val http = startFileBridge(dir.resolve("data"), worktree, home, opened)

            val diff = http.diff()

            assertEquals(HttpStatusCode.OK, diff.status, diff.bodyAsText())
            assertTrue("+# Weather, relative" in diff.patch())
        }

    /** A shell script standing in for git, made executable. */
    private fun fakeGit(
        name: String,
        script: String,
    ): Path =
        write(dir, "bin/$name", "#!/bin/sh\n$script\n").also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }

    @Test
    fun a_git_too_old_for_the_overrides_or_one_that_ignores_them_shows_no_diffs() =
        testApplication {
            committed("a.txt" to "a\n")
            write(project, "a.txt", "changed\n")
            val realGit = checkNotNull(findGit())
            val old =
                fakeGit(
                    "old-git",
                    "[ \"$1\" = --version ] && { echo 'git version 2.30.9'; exit 0; }\nexec \"$realGit\" \"$@\"",
                )
            val deaf = fakeGit("deaf-git", "unset GIT_CONFIG_COUNT\nexec \"$realGit\" \"$@\"")
            val huge =
                fakeGit(
                    "huge-git",
                    "[ \"$1\" = --version ] && { echo 'git version 2.99999999999'; exit 0; }\nexec \"$realGit\" \"$@\"",
                )
            val scope = FileScope(home, listOf(home))
            val http = startFileBridge(dir.resolve("data"), project, home, opened, differ = GitDiffer(scope, git = old))

            val tooOld = http.diff()
            val ignoring = GitDiffer(scope, git = deaf)

            assertEquals(HttpStatusCode.Conflict, tooOld.status)
            assertEquals(FileErrorCodes.NOT_A_REPO, tooOld.errorCode())
            assertEquals(HttpStatusCode.OK, http.get("/files?session=$FILES_SESSION&path=").status)
            val refused =
                assertFailsWith<SessionException.Conflict> { ignoring.diff(project.toString(), DiffScope.HEAD, null) }
            assertEquals(FileErrorCodes.NOT_A_REPO, refused.code)
            // A version too big to read is no version, not a crash at start-up.
            val unreadable =
                assertFailsWith<SessionException.Conflict> {
                    GitDiffer(scope, git = huge).diff(project.toString(), DiffScope.HEAD, null)
                }
            assertEquals(FileErrorCodes.NOT_A_REPO, unreadable.code)
        }
}
