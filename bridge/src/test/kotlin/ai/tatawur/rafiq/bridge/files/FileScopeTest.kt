package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.BridgeConfig
import ai.tatawur.rafiq.bridge.fileScopeFor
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

    private val home: Path by lazy { Files.createDirectories(dir.resolve("users/me")) }

    /** Stands in for the system folders, because the test's temporary folder is inside one on some systems. */
    private val system: Path by lazy { Files.createDirectories(dir.resolve("system")) }

    private fun scope(
        roots: List<Path> = emptyList(),
        private: List<Path> = emptyList(),
    ) = FileScope(home, roots, private, systemFolders = listOf(system))

    private fun folder(name: String): String = Files.createDirectories(home.resolve(name)).toString()

    @Test
    fun the_folder_of_bridge_conf_is_never_served_even_inside_your_home() {
        val configHome = Files.createDirectories(home.resolve("settings"))
        Files.createDirectories(configHome.resolve("rafiq"))
        val config = BridgeConfig.fromEnvironment(mapOf("RAFIQ_PROJECT_ROOTS" to home.toString()))
        val scope = fileScopeFor(config, mapOf("XDG_CONFIG_HOME" to configHome.toString()), home)

        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, configHome.resolve("rafiq").toString()))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, configHome.toString()), "a folder that holds it")
        scope.folder(folder("weather-app"))
    }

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
        val scope = scope()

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
                folder(".claude/projects"),
                folder(".azure"),
                folder(".password-store"),
                folder(".npm"),
                folder(".terraform.d"),
                folder(".gh"),
                folder("Library/Keychains"),
            )
        refused.forEach { assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, it), it) }
        assertEquals(home.toRealPath().resolve("code/weather-app"), scope.folder(folder("code/weather-app")).root)
        assertEquals(home.toRealPath().resolve(".local/bin"), scope.folder(folder(".local/bin")).root)
    }

    @Test
    fun without_roots_system_folders_and_other_users_homes_are_refused() {
        val scope = scope()
        val otherUser = Files.createDirectories(home.resolveSibling("someone-else/code")).toString()
        val systemFolder = Files.createDirectories(system.resolve("srv/site")).toString()

        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, otherUser))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, systemFolder))
        // With roots set, the roots decide instead.
        assertEquals(Path.of(systemFolder).toRealPath(), scope(roots = listOf(system)).folder(systemFolder).root)
    }

    @Test
    fun a_home_inside_a_system_folder_still_serves_its_own_projects() {
        val rootHome = Files.createDirectories(system.resolve("root"))
        val scope = FileScope(rootHome, systemFolders = listOf(system))
        val project = Files.createDirectories(rootHome.resolve("code/weather-app"))

        assertEquals(project.toRealPath(), scope.folder(project.toString()).root)
    }

    @Test
    fun the_real_system_folders_are_refused_by_default() {
        val scope = FileScope(home)

        listOf("/etc", "/usr/bin", "/var").forEach { assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, it), it) }
    }

    @Test
    fun folders_for_libraries_runtime_state_crash_dumps_and_apps_are_system_folders() {
        val scope = FileScope(home)

        listOf("/run/user", "/lib/modules", "/lib64/security", "/cores/dumps", "/Applications/Editor.app").forEach {
            assertFalse(scope.allows(Path.of(it)), it)
        }
    }

    @Test
    fun home_slash_allows_system_folders() {
        val scope = FileScope(home = Path.of("/"))
        val etc = Path.of("/etc").toRealPath()
        assertFalse(scope.allows(etc), "HOME=/ allows $etc")
    }

    @Test
    fun a_home_that_is_the_root_or_a_system_folder_serves_nothing_without_roots() {
        val project = folder("code/weather-app")

        // With a home of / every folder would be inside it, and a home that is a system folder vouches for none.
        assertEquals(
            FileErrorCodes.NO_PROJECT,
            refusal(FileScope(Path.of("/"), systemFolders = listOf(system)), project),
        )
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(FileScope(Path.of("/"), systemFolders = emptyList()), project))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(FileScope(home, systemFolders = listOf(home)), project))
        assertEquals(FileErrorCodes.NO_PROJECT, refusal(FileScope(dir, systemFolders = listOf(system)), project))
        // Roots still work.
        val withRoots = FileScope(Path.of("/"), projectRoots = listOf(home), systemFolders = listOf(system))
        assertEquals(Path.of(project).toRealPath(), withRoots.folder(project).root)
    }

    @Test
    fun with_project_roots_set_only_folders_inside_them_are_served() {
        val code = Files.createDirectories(home.resolve("code"))
        val scope = scope(roots = listOf(code))

        assertEquals(FileErrorCodes.NO_PROJECT, refusal(scope, folder("notes")))
        assertEquals(code.toRealPath().resolve("weather-app"), scope.folder(folder("code/weather-app")).root)
    }

    @Test
    fun the_bridge_data_folder_is_never_a_project_or_inside_one() {
        val data = Files.createDirectories(home.resolve("code/rafiq-data"))
        val scope = scope(private = listOf(data))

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
