package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.projects.PathScope
import ai.tatawur.rafiq.bridge.projects.realPathOrNull
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Which session folders the file and diff routes may read, and what inside them stays hidden.
 *
 * A tmux session's folder is its pane's working folder, so it can be anything, `~/.ssh` included. A folder is
 * refused when it is the file system root, your home folder or a folder above it, when it is inside a folder of
 * your home that holds keys and credentials ([PRIVATE_HOME_FOLDERS]), or when it is inside or holds one of
 * [privateFolders]. With [projectRoots] set, it must also be inside one of them. With none set, it must also stay
 * out of the [systemFolders] and out of the home folders of other users, the folders next to yours. A folder inside
 * your own home is never a system folder, so a home such as `/var/lib/agent` still serves its projects. But a home
 * that is `/`, a system folder, or a folder above one cannot vouch for anything: with it and no [projectRoots],
 * every folder is refused, and the bridge says so once when it starts.
 *
 * @param home your home folder.
 * @param projectRoots the roots from `RAFIQ_PROJECT_ROOTS`. Empty allows any folder the other rules allow.
 * @param privateFolders folders never served, such as the bridge's data folder with its database and credentials.
 * @param systemFolders the operating system's own folders, refused when [projectRoots] is empty.
 */
class FileScope(
    private val home: Path = Path.of(System.getProperty("user.home")),
    projectRoots: List<Path> = emptyList(),
    private val privateFolders: List<Path> = emptyList(),
    private val systemFolders: List<Path> = SYSTEM_FOLDERS.map(Path::of),
) {
    private val roots = projectRoots.takeIf { it.isNotEmpty() }?.let(::PathScope)

    /** Your home, when it can be told apart from the system's folders. Null for `/`, `/root` or `/usr`, say. */
    private val ownHome: Path? =
        realPathOrNull(home)?.takeIf { real ->
            real.parent != null && systemPaths().none { it.startsWith(real) }
        }

    init {
        if (ownHome == null && roots == null) {
            LoggerFactory.getLogger(FileScope::class.java).warn(
                "File access needs RAFIQ_PROJECT_ROOTS when the home folder is / or a system folder. " +
                    "Until it is set, your phone cannot read files or diffs.",
            )
        }
    }

    /**
     * The project folder at [projectPath], a session's folder.
     *
     * @throws SessionException.Conflict with [FileErrorCodes.NO_PROJECT] when it is gone or refused. The message
     *   names no path, because it goes to your phone.
     */
    internal fun folder(projectPath: String): ProjectFolder {
        val real =
            existingFolder(projectPath)
                ?: throw noProject("The session's project folder is not a folder on your server.")
        if (!allows(real)) {
            throw noProject("Rafiq does not show files of this session's folder. Start it in a project folder.")
        }
        return ProjectFolder(real)
    }

    /**
     * True when [real], a folder with every symlink followed, may be read as a project folder. The diff routes also
     * ask it about the main repository of a linked worktree, which git reads with the worktree.
     */
    internal fun allows(real: Path): Boolean {
        val realHome = realPathOrNull(home)
        val privateHome =
            realHome
                ?.let { h ->
                    PRIVATE_HOME_FOLDERS.mapNotNull { realPathOrNull(h.resolve(it)) }
                }.orEmpty()
        val private = privateFolders.mapNotNull(::realPathOrNull)
        return when {
            real.parent == null || (realHome != null && realHome.startsWith(real)) -> false
            privateHome.any(real::startsWith) -> false
            private.any { real.startsWith(it) || it.startsWith(real) } -> false
            roots != null -> roots.containsReal(real)
            ownHome == null -> false
            else -> !isSystemOrOtherHome(real, ownHome)
        }
    }

    /**
     * True when [real] is in a system folder, or in a folder next to your home, which is another user's. A folder
     * inside your own home is neither, also when your home is inside a system folder.
     */
    private fun isSystemOrOtherHome(
        real: Path,
        ownHome: Path,
    ): Boolean {
        if (real.startsWith(ownHome)) return false
        return systemPaths().any(real::startsWith) || real.startsWith(ownHome.parent)
    }

    /**
     * The [systemFolders] both as named and with symlinks followed. On a Linux with a merged `/usr`, `/lib` is a
     * symlink to `/usr/lib`, and either spelling must match.
     */
    private fun systemPaths(): List<Path> = systemFolders.flatMap { listOfNotNull(it, realPathOrNull(it)) }.distinct()

    private fun existingFolder(projectPath: String): Path? =
        try {
            Path.of(projectPath)
        } catch (_: InvalidPathException) {
            null
        }?.takeIf { it.isAbsolute }?.let(::realPathOrNull)?.takeIf { Files.isDirectory(it) }

    private fun noProject(message: String) = SessionException.Conflict(FileErrorCodes.NO_PROJECT, message)

    companion object {
        /** Folders of your home that hold keys, tokens and credentials. No session folder may be inside one. */
        val PRIVATE_HOME_FOLDERS =
            listOf(
                ".ssh",
                ".aws",
                ".azure",
                ".gnupg",
                ".password-store",
                ".config",
                ".kube",
                ".docker",
                ".local/share",
                ".claude",
                ".npm",
                ".terraform.d",
                ".gh",
                // macOS: Keychains and Application Support.
                "Library",
            )

        /** The operating system's folders, refused as project folders when no project roots are set. */
        val SYSTEM_FOLDERS =
            listOf(
                "/etc",
                "/usr",
                "/bin",
                "/sbin",
                "/var",
                "/private",
                "/System",
                "/Library",
                "/opt",
                "/proc",
                "/sys",
                "/dev",
                "/boot",
                "/root",
                "/run",
                "/lib",
                "/lib64",
                "/cores",
                "/Applications",
            )
    }
}
