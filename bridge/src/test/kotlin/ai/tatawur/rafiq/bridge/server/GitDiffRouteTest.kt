package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.files.FileScope
import ai.tatawur.rafiq.bridge.files.GitDiffer
import ai.tatawur.rafiq.bridge.files.findGit
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_BYTES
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
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `GET /git/diff` over HTTP, against real git repositories. */
@Timeout(120)
class GitDiffRouteTest {
    @TempDir
    lateinit var dir: Path

    private val opened = mutableListOf<BridgeFixture>()
    private val home: Path by lazy { Files.createDirectories(dir.resolve("home")) }
    private val project: Path by lazy { Files.createDirectories(home.resolve("code/weather-app")) }

    @AfterEach
    fun closeFixtures() = opened.forEach(BridgeFixture::close)

    private suspend fun HttpClient.diff(
        scope: String? = null,
        path: String? = null,
    ): HttpResponse =
        get("/git/diff") {
            parameter("session", FILES_SESSION)
            scope?.let { parameter("scope", it) }
            path?.let { parameter("path", it) }
        }

    private suspend fun HttpResponse.gitDiff() = protocolJson.decodeFromString(GitDiff.serializer(), bodyAsText())

    /** A repository with one commit holding `src/App.kt`, `old-name.md`, `.env` and `staged.md`. */
    private fun committedProject() {
        git(project, "init", "-q", "-b", "main")
        write(project, "src/App.kt", "fun main() {\n    println(\"hi\")\n}\n")
        write(project, "old-name.md", "a document that keeps its text when it moves\n".repeat(3))
        write(project, ".env", "API_KEY=first-placeholder\n")
        write(project, "staged.md", "before\n")
        git(project, "add", "-A")
        git(project, "commit", "-q", "-m", "Start")
    }

    @Test
    fun each_scope_lists_its_files_and_the_patch_leaves_secrets_out() =
        testApplication {
            committedProject()
            write(project, "src/App.kt", "fun main() {\n    println(\"hello\")\n}\n")
            git(project, "mv", "old-name.md", "new-name.md")
            write(project, ".env", "API_KEY=second-placeholder\n")
            write(project, "staged.md", "after\n")
            git(project, "add", "staged.md")
            write(project, "notes.md", "not tracked yet\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val all = http.diff().gitDiff()

            assertEquals(DiffScope.HEAD, all.scope)
            assertEquals(
                setOf(
                    DiffFile(".env", change = FileChangeKind.MODIFIED, additions = 1, deletions = 1, withheld = true),
                    DiffFile("new-name.md", "old-name.md", FileChangeKind.RENAMED, additions = 0, deletions = 0),
                    DiffFile("src/App.kt", change = FileChangeKind.MODIFIED, additions = 1, deletions = 1),
                    DiffFile("staged.md", change = FileChangeKind.MODIFIED, additions = 1, deletions = 1),
                ),
                all.files.toSet(),
            )
            assertTrue("+    println(\"hello\")" in all.patch)
            assertTrue("+after" in all.patch)
            assertFalse("placeholder" in all.patch)
            assertEquals(listOf("notes.md"), all.untracked)

            val staged = http.diff("staged").gitDiff()
            assertEquals(setOf("new-name.md", "staged.md"), staged.files.map { it.path }.toSet())
            assertFalse("hello" in staged.patch)
            assertEquals(emptyList(), staged.untracked)

            val unstaged = http.diff("unstaged").gitDiff()
            assertEquals(setOf(".env", "src/App.kt"), unstaged.files.map { it.path }.toSet())
            assertFalse("+after" in unstaged.patch)
        }

    @Test
    fun one_file_gets_its_own_patch_and_a_withheld_or_outside_path_is_refused() =
        testApplication {
            committedProject()
            write(project, "src/App.kt", "fun main() {}\n")
            write(project, "staged.md", "after\n")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val one = http.diff(path = "staged.md").gitDiff()

            assertEquals(2, one.files.size)
            assertTrue("+after" in one.patch)
            assertFalse("App.kt" in one.patch)
            assertEquals(FileErrorCodes.WITHHELD, http.diff(path = ".env").errorCode())
            assertEquals(FileErrorCodes.OUTSIDE_PROJECT, http.diff(path = "../other/file.md").errorCode())
            assertEquals(FileErrorCodes.GIT_INTERNALS, http.diff(path = ".git/config").errorCode())
            assertEquals(FileErrorCodes.INVALID_SCOPE, http.diff(scope = "merge_base").errorCode())
        }

    @Test
    fun a_repository_config_that_runs_commands_runs_none_of_them() =
        testApplication {
            committedProject()
            val ran = Files.createDirectories(dir.resolve("ran"))
            // Each hook leaves a file named after itself in `ran` if git runs it.
            val config =
                listOf(
                    "diff.external" to "touch $ran/external",
                    "diff.evil.textconv" to "sh -c 'touch $ran/textconv; cat \"$1\"' -",
                    "diff.evil.command" to "touch $ran/driver-command",
                    "filter.evil.clean" to "sh -c 'touch $ran/clean; cat'",
                    "filter.evil.process" to "touch $ran/process",
                    "core.fsmonitor" to "touch $ran/fsmonitor",
                    "core.pager" to "touch $ran/pager",
                )
            config.forEach { (key, value) -> git(project, "config", key, value) }
            write(project, ".gitattributes", "*.kt filter=evil diff=evil\n")
            write(project, "src/App.kt", "fun main() {}\n")
            // An old timestamp makes git look at the file's content, which is when it would run the clean filter.
            Files.setLastModifiedTime(project.resolve("src/App.kt"), FileTime.fromMillis(0))
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val diff = http.diff()

            assertEquals(HttpStatusCode.OK, diff.status)
            assertTrue("+fun main() {}" in diff.gitDiff().patch)
            assertEquals(emptyList(), Files.list(ran).use { it.toList() }.map { it.fileName.toString() })
        }

    @Test
    fun a_folder_inside_a_bigger_repository_sees_only_its_own_changes() =
        testApplication {
            committedProject()
            val inner = Files.createDirectories(project.resolve("src"))
            write(project, "src/App.kt", "fun main() {}\n")
            write(project, "staged.md", "after\n")
            val http = startFileBridge(dir.resolve("data"), inner, home, opened)

            val diff = http.diff().gitDiff()

            assertEquals(listOf("App.kt"), diff.files.map { it.path })
            assertFalse("staged.md" in diff.patch)
            assertTrue("a/App.kt" in diff.patch)
        }

    @Test
    fun a_new_repository_without_commits_diffs_against_nothing() =
        testApplication {
            git(project, "init", "-q")
            write(project, "README.md", "# Weather\n")
            git(project, "add", "README.md")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val diff = http.diff().gitDiff()

            assertEquals(
                listOf(DiffFile("README.md", change = FileChangeKind.ADDED, additions = 1, deletions = 0)),
                diff.files,
            )
            assertTrue("+# Weather" in diff.patch)
        }

    @Test
    fun a_huge_patch_is_cut_at_a_line_and_says_so() =
        testApplication {
            committedProject()
            val line = "y".repeat(79) + "\n"
            write(project, "generated.txt", line.repeat(MAX_DIFF_BYTES / line.length + 100))
            git(project, "add", "generated.txt")
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val diff = http.diff().gitDiff()

            assertTrue(diff.truncated)
            assertTrue(diff.patch.length <= MAX_DIFF_BYTES)
            assertTrue(diff.patch.endsWith("\n"))
            assertEquals(listOf("generated.txt"), diff.files.map { it.path })
        }

    @Test
    fun a_folder_outside_git_is_refused_with_its_own_code() =
        testApplication {
            val plain = startFileBridge(dir.resolve("data"), project, home, opened)
            val notRepo = plain.diff()
            assertEquals(HttpStatusCode.Conflict, notRepo.status)
            assertEquals(FileErrorCodes.NOT_A_REPO, notRepo.errorCode())
        }

    @Test
    fun a_git_that_hangs_is_killed_and_reported() =
        testApplication {
            val realGit = checkNotNull(findGit())
            // Passes the start-up check, then hangs on every call a request makes.
            val hang =
                write(
                    dir,
                    "bin/slow-git",
                    "#!/bin/sh\ncase \"$1\" in --version|config) exec \"$realGit\" \"$@\";; esac\nexec sleep 60\n",
                )
            Files.setPosixFilePermissions(hang, PosixFilePermissions.fromString("rwx------"))
            val differ = GitDiffer(FileScope(home, listOf(home)), git = hang, callTimeout = 1.seconds)
            val http = startFileBridge(dir.resolve("data"), project, home, opened, differ = differ)

            val answer = http.diff()

            assertEquals(HttpStatusCode.Conflict, answer.status)
            assertEquals(FileErrorCodes.GIT_FAILED, answer.errorCode())
        }
}
