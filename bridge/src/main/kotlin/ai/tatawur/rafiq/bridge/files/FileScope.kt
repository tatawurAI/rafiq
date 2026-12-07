package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.projects.PathScope
import ai.tatawur.rafiq.bridge.projects.realPathOrNull
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Which session folders the file and diff routes may read, and what inside them stays hidden.
 *
 * A tmux session's folder is its pane's working folder, so it can be anything, `~/.ssh` included. A folder is
 * refused when it is the file system root, your home folder or a folder above it, when it is inside a folder of
 * your home that holds keys and credentials ([PRIVATE_HOME_FOLDERS]), or when it is inside or holds one of
 * [privateFolders]. With [projectRoots] set, it must also be inside one of them.
 *
 * @param home your home folder.
 * @param projectRoots the roots from `RAFIQ_PROJECT_ROOTS`. Empty allows any other folder.
 * @param privateFolders folders never served, such as the bridge's data folder with its database and credentials.
 */
class FileScope(
    private val home: Path = Path.of(System.getProperty("user.home")),
    projectRoots: List<Path> = emptyList(),
    private val privateFolders: List<Path> = emptyList(),
) {
    private val roots = projectRoots.takeIf { it.isNotEmpty() }?.let(::PathScope)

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
        val realHome = realPathOrNull(home)
        val privateHome =
            realHome
                ?.let { h ->
                    PRIVATE_HOME_FOLDERS.mapNotNull { realPathOrNull(h.resolve(it)) }
                }.orEmpty()
        val private = privateFolders.mapNotNull(::realPathOrNull)
        val refused =
            when {
                real.parent == null || (realHome != null && realHome.startsWith(real)) -> true
                privateHome.any(real::startsWith) -> true
                private.any { real.startsWith(it) || it.startsWith(real) } -> true
                else -> roots?.containsReal(real) == false
            }
        if (refused) {
            throw noProject(
                "Rafiq does not show files of this session's folder. Start it in a project folder.",
            )
        }
        return ProjectFolder(real)
    }

    private fun existingFolder(projectPath: String): Path? =
        try {
            Path.of(projectPath)
        } catch (_: InvalidPathException) {
            null
        }?.takeIf { it.isAbsolute }?.let(::realPathOrNull)?.takeIf { Files.isDirectory(it) }

    private fun noProject(message: String) = SessionException.Conflict(FileErrorCodes.NO_PROJECT, message)

    companion object {
        /** Folders of your home that hold keys, tokens and credentials. No session folder may be inside one. */
        val PRIVATE_HOME_FOLDERS = listOf(".ssh", ".aws", ".gnupg", ".config", ".kube", ".docker", ".local/share")
    }
}
