package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.files.FileScope
import ai.tatawur.rafiq.bridge.files.ProjectFileBrowser
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.MAX_FILE_BYTES
import ai.tatawur.rafiq.protocol.api.MAX_FILE_ENTRIES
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `GET /files` and `GET /files/content` over HTTP, against real folders, files and symlinks. */
@Timeout(60)
class FileRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val opened = mutableListOf<BridgeFixture>()
    private val home: Path by lazy { Files.createDirectories(dir.resolve("home")) }
    private val project: Path by lazy { Files.createDirectories(home.resolve("code/weather-app")) }

    /** A file next to the project, which no path from the phone may reach. */
    private val outsideSecret: Path by lazy { write(home, "code/private.txt", "outside-the-project") }

    @AfterEach
    fun closeFixtures() = opened.forEach(BridgeFixture::close)

    private suspend fun HttpClient.list(
        path: String,
        after: String? = null,
    ): HttpResponse =
        get("/files") {
            parameter("session", FILES_SESSION)
            parameter("path", path)
            after?.let { parameter("after", it) }
        }

    private suspend fun HttpClient.read(path: String): HttpResponse =
        get("/files/content") {
            parameter("session", FILES_SESSION)
            parameter("path", path)
        }

    private suspend fun HttpResponse.listing() = protocolJson.decodeFromString(FileListing.serializer(), bodyAsText())

    private suspend fun HttpResponse.content() = protocolJson.decodeFromString(FileContent.serializer(), bodyAsText())

    @Test
    fun a_folder_lists_sorted_entries_without_git_and_marks_links_and_secrets() =
        testApplication {
            write(project, "src/App.kt", "fun main() {}\n")
            write(project, "README.md", "# Weather\n")
            write(project, ".env", "API_KEY=replace-with-a-long-random-value\n")
            write(project, ".git/config", "[core]\n")
            Files.createSymbolicLink(project.resolve("to-etc"), Path.of("/etc"))
            Files.createSymbolicLink(project.resolve("readme-link"), project.resolve("README.md"))
            Files.createSymbolicLink(project.resolve("settings.txt"), project.resolve(".env"))
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val root = http.list("")

            assertEquals(HttpStatusCode.OK, root.status)
            assertEquals(
                listOf(
                    FileEntry(".env", FileKind.FILE, sizeBytes = 41, withheld = true),
                    FileEntry("README.md", FileKind.FILE, sizeBytes = 10),
                    FileEntry("readme-link", FileKind.FILE, sizeBytes = 10, link = true),
                    FileEntry("settings.txt", FileKind.FILE, sizeBytes = 41, link = true, withheld = true),
                    FileEntry("src", FileKind.FOLDER),
                    FileEntry("to-etc", FileKind.OTHER, link = true),
                ),
                root.listing().entries,
            )
            assertNull(root.listing().nextCursor)
            assertEquals(listOf(FileEntry("App.kt", FileKind.FILE, sizeBytes = 14)), http.list("src").listing().entries)
        }

    @Test
    fun a_big_folder_comes_in_pages_that_meet_without_a_gap() =
        testApplication {
            val names = (1..MAX_FILE_ENTRIES + 2).map { "file-%04d.txt".format(it) }
            names.forEach { Files.createFile(project.resolve(it)) }
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val first = http.list("").listing()
            val second = http.list("", after = first.nextCursor).listing()

            assertEquals(MAX_FILE_ENTRIES, first.entries.size)
            assertEquals(names, (first.entries + second.entries).map { it.name })
            assertNull(second.nextCursor)
        }

    @Test
    fun a_file_comes_as_text_a_binary_file_without_it_and_a_huge_one_cut_at_a_line() =
        testApplication {
            write(project, "notes.md", "first line\nsecond line\n")
            Files.write(project.resolve("logo.png"), byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 0, 0, 1))
            val line = "x".repeat(99) + "\n"
            write(project, "big.log", line.repeat(MAX_FILE_BYTES / line.length + 50))
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            assertEquals(FileContent("notes.md", 23, "first line\nsecond line\n"), http.read("notes.md").content())
            assertEquals(FileContent("logo.png", 5, binary = true), http.read("logo.png").content())
            val big = http.read("big.log").content()
            assertTrue(big.truncated)
            assertEquals(Files.size(project.resolve("big.log")), big.sizeBytes)
            val text = big.text.orEmpty()
            assertTrue(text.length <= MAX_FILE_BYTES && text.endsWith("\n") && text.length % line.length == 0)
        }

    @Test
    fun paths_that_leave_the_project_are_refused_however_they_are_written() =
        testApplication {
            outsideSecret
            write(project, "docs/guide.md", "guide\n")
            Files.createSymbolicLink(project.resolve("etc-link"), Path.of("/etc"))
            Files.createSymbolicLink(project.resolve("private-link"), outsideSecret)
            Files.createSymbolicLink(project.resolve("sibling"), project.parent)
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val refused =
                mapOf(
                    "../private.txt" to FileErrorCodes.OUTSIDE_PROJECT,
                    "docs/../../private.txt" to FileErrorCodes.OUTSIDE_PROJECT,
                    "/etc/passwd" to FileErrorCodes.INVALID_PATH,
                    outsideSecret.toString() to FileErrorCodes.INVALID_PATH,
                    "etc-link/passwd" to FileErrorCodes.OUTSIDE_PROJECT,
                    "private-link" to FileErrorCodes.OUTSIDE_PROJECT,
                    "sibling/private.txt" to FileErrorCodes.OUTSIDE_PROJECT,
                    "bad\u0000name" to FileErrorCodes.INVALID_PATH,
                )
            for ((path, code) in refused) {
                val answer = http.read(path)
                assertEquals(code, answer.errorCode(), path)
                assertFalse(answer.bodyAsText().contains("outside-the-project"), path)
            }
            assertEquals(FileErrorCodes.OUTSIDE_PROJECT, http.list("..").errorCode())
            assertEquals(FileErrorCodes.OUTSIDE_PROJECT, http.list("etc-link").errorCode())
            // Encoded by hand, so the dots reach the bridge as %2e and are decoded there.
            val encoded = http.get("/files/content?session=$FILES_SESSION&path=%2e%2e%2fprivate.txt")
            assertEquals(HttpStatusCode.Forbidden, encoded.status)
            assertEquals(FileErrorCodes.OUTSIDE_PROJECT, encoded.errorCode())
        }

    @Test
    fun git_internals_secrets_loops_and_pipes_are_refused() =
        testApplication {
            write(project, ".git/config", "[remote \"origin\"]\n")
            write(project, ".env", "API_KEY=replace-with-a-long-random-value\n")
            write(project, "keys/server.PEM", "-----BEGIN PRIVATE KEY-----\n")
            Files.createSymbolicLink(project.resolve("git-link"), project.resolve(".git"))
            Files.createSymbolicLink(project.resolve("notes.txt"), project.resolve(".env"))
            Files.createSymbolicLink(project.resolve("loop-a"), project.resolve("loop-b"))
            Files.createSymbolicLink(project.resolve("loop-b"), project.resolve("loop-a"))
            val fifo = ProcessBuilder("mkfifo", project.resolve("pipe").toString()).start()
            assertEquals(0, fifo.waitFor())
            val http = startFileBridge(dir.resolve("data"), project, home, opened)

            val refused =
                mapOf(
                    ".git/config" to (HttpStatusCode.Forbidden to FileErrorCodes.GIT_INTERNALS),
                    "docs/../.git/config" to (HttpStatusCode.Forbidden to FileErrorCodes.GIT_INTERNALS),
                    "git-link/config" to (HttpStatusCode.Forbidden to FileErrorCodes.GIT_INTERNALS),
                    ".env" to (HttpStatusCode.Forbidden to FileErrorCodes.WITHHELD),
                    "keys/server.PEM" to (HttpStatusCode.Forbidden to FileErrorCodes.WITHHELD),
                    "notes.txt" to (HttpStatusCode.Forbidden to FileErrorCodes.WITHHELD),
                    "loop-a" to (HttpStatusCode.NotFound to FileErrorCodes.FILE_NOT_FOUND),
                    "missing.md" to (HttpStatusCode.NotFound to FileErrorCodes.FILE_NOT_FOUND),
                    "pipe" to (HttpStatusCode.BadRequest to FileErrorCodes.NOT_A_FILE),
                    "keys" to (HttpStatusCode.BadRequest to FileErrorCodes.NOT_A_FILE),
                )
            for ((path, expected) in refused) {
                val answer = http.read(path)
                assertEquals(expected, answer.status to answer.errorCode(), path)
            }
            assertEquals(FileErrorCodes.GIT_INTERNALS, http.list(".git").errorCode())
            assertEquals(FileErrorCodes.GIT_INTERNALS, http.list("git-link").errorCode())
        }

    @Test
    fun a_file_swapped_after_its_checks_is_not_read() =
        testApplication {
            outsideSecret
            write(project, "notes.md", "notes\n")
            write(project, "docs/guide.md", "guide\n")
            var swap: (Path) -> Unit = {}
            val browser = ProjectFileBrowser(FileScope(home, listOf(home)), beforeOpen = { swap(it) })
            val http = startFileBridge(dir.resolve("data"), project, home, opened, browser = browser)

            // Same name, other file: a hard link to a file outside has no symlink to give it away.
            swap = { file ->
                Files.delete(file)
                Files.createLink(file, outsideSecret)
            }
            val hardLink = http.read("notes.md")
            // A folder on the way moves out of the project and a symlink takes its place: the same file, outside.
            swap = {
                val moved = Files.move(project.resolve("docs"), dir.resolve("moved-docs"))
                Files.createSymbolicLink(project.resolve("docs"), moved)
            }
            val folderLink = http.read("docs/guide.md")

            assertEquals(HttpStatusCode.NotFound, hardLink.status)
            assertFalse("outside-the-project" in hardLink.bodyAsText())
            assertEquals(HttpStatusCode.NotFound, folderLink.status)
            assertFalse("guide" in folderLink.bodyAsText())
        }

    @Test
    fun a_pipe_swapped_in_after_its_checks_times_out_instead_of_hanging() =
        testApplication {
            write(project, "notes.md", "notes\n")
            val browser =
                ProjectFileBrowser(FileScope(home, listOf(home)), readTimeout = 1.seconds, beforeOpen = { file ->
                    Files.delete(file)
                    assertEquals(0, ProcessBuilder("mkfifo", file.toString()).start().waitFor())
                })
            val http = startFileBridge(dir.resolve("data"), project, home, opened, browser = browser)

            val answer = http.read("notes.md")

            assertEquals(HttpStatusCode.Conflict, answer.status)
            assertEquals(FileErrorCodes.READ_TIMED_OUT, answer.errorCode())
        }

    @Test
    fun the_session_must_be_named_visible_and_in_a_project_folder() =
        testApplication {
            val http = startFileBridge(dir.resolve("data"), home, home, opened)

            assertEquals(FileErrorCodes.MISSING_SESSION, http.get("/files").errorCode())
            assertEquals(HttpStatusCode.NotFound, http.get("/files?session=ses_other").status)
            // A session that runs in your home folder would put every file you own on your phone.
            val atHome = http.list("")
            assertEquals(HttpStatusCode.Conflict, atHome.status)
            assertEquals(FileErrorCodes.NO_PROJECT, atHome.errorCode())
            val withoutToken = client.get("/files?session=$FILES_SESSION&path=")
            assertEquals(HttpStatusCode.Unauthorized, withoutToken.status)
        }
}
