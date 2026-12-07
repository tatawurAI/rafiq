package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Which session folders the file and diff routes may read, and which git they run. */
class FileScopeTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path by lazy { Files.createDirectories(dir.resolve("home")) }

    private fun folder(name: String): String = Files.createDirectories(home.resolve(name)).toString()

    /** The code of the refusal, after checking its message names no folder of the test. */
    private fun refusal(
        scope: FileScope,
        path: String,
    ): String {
        val refused = assertFailsWith<SessionException.Conflict>(path) { scope.folder(path) }
        val message = refused.message.orEmpty()
        assertFalse(dir.toString() in message || dir.toRealPath().toString() in message, message)
        return refused.code
    }

    @Test
    fun folders_that_hold_keys_or_hold_your_home_are_refused() {
        val scope = FileScope(home)

        val refused =
            listOf(
                "/",
                dir.toString(),
                home.toString(),
                folder(".ssh"),
                folder(".aws/sso"),
                folder(".gnupg"),
                folder(".config/gh"),
                folder(".kube"),
                folder(".docker"),
                folder(".local/share/keyrings"),
            )
        refused.forEach { assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, it), it) }
        assertEquals(home.toRealPath().resolve("code/weather-app"), scope.folder(folder("code/weather-app")).root)
        assertEquals(home.toRealPath().resolve(".local/bin"), scope.folder(folder(".local/bin")).root)
    }

    @Test
    fun with_project_roots_set_only_folders_inside_them_are_served() {
        val code = Files.createDirectories(home.resolve("code"))
        val scope = FileScope(home, projectRoots = listOf(code))

        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, folder("notes")))
        assertEquals(code.toRealPath().resolve("weather-app"), scope.folder(folder("code/weather-app")).root)
    }

    @Test
    fun the_bridge_data_folder_is_never_a_project_or_inside_one() {
        val data = Files.createDirectories(home.resolve("code/rafiq-data"))
        val scope = FileScope(home, privateFolders = listOf(data))

        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, data.toString()))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, folder("code/rafiq-data/hook")))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, folder("code")))
        scope.folder(folder("code-other"))
    }

    @Test
    fun git_is_found_only_in_absolute_path_entries() {
        val relative = Files.createDirectories(dir.resolve("relative"))
        val absolute = Files.createDirectories(dir.resolve("absolute"))
        val executable = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        listOf(relative, absolute).forEach { Files.createFile(it.resolve("git"), executable) }
        // Relative to the current folder, which these entries would be read against.
        val cwdRelative =
            Path
                .of("")
                .toAbsolutePath()
                .relativize(relative)
                .toString()

        assertEquals(absolute.resolve("git"), findGit(":$cwdRelative:.:${dir.resolve("empty")}:$absolute"))
        assertEquals(null, findGit(":.:$cwdRelative"))
    }
}
