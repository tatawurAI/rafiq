package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.projects.PathScope
import ai.tatawur.rafiq.bridge.projects.realPathOrNull
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * A session's project folder as the file routes see it: the one folder they read from, and the check that keeps
 * every path from a request inside it.
 *
 * @property root the folder's real path.
 */
internal class ProjectFolder private constructor(
    val root: Path,
) {
    private val scope = PathScope(listOf(root))

    /**
     * A path from a request, after the checks that need no disk: it is relative, it stays inside [root] once `..`
     * is folded away, and it is not in `.git`.
     *
     * @property plain the absolute path it names, not yet resolved on disk.
     * @property relative the same path relative to [root], with `/` between parts. Empty for [root] itself.
     */
    class Requested(
        val plain: Path,
        val relative: String,
    ) {
        /** The last part of the path, or empty for the project folder. */
        val name: String get() = plain.fileName?.toString().orEmpty()
    }

    /**
     * Checks [raw], a path relative to [root], without touching the disk.
     *
     * @throws SessionException.Invalid for an absolute or malformed path.
     * @throws SessionException.Forbidden when it leaves [root] or is in `.git`.
     */
    fun request(raw: String): Requested {
        val given =
            try {
                Path.of(raw).takeUnless { it.isAbsolute }
            } catch (_: InvalidPathException) {
                null
            } ?: throw SessionException.Invalid(
                FileErrorCodes.INVALID_PATH,
                "path must be a valid path relative to the session's project folder.",
            )
        val plain = root.resolve(given).normalize()
        return Requested(plain, relativeInside(plain).joinToString("/"))
    }

    /** [plain] relative to [root]. Refuses a path outside [root] or inside `.git`. */
    private fun relativeInside(plain: Path): Path {
        if (!plain.startsWith(root)) throw outside()
        return root.relativize(plain).also { if (isGitInternals(it)) throw gitInternals() }
    }

    /**
     * The real path of [requested], with every symlink followed.
     *
     * @throws SessionException.Forbidden when a symlink leads out of [root] or into `.git`.
     * @throws SessionException.NotFound when nothing is there.
     */
    fun resolve(requested: Requested): Path =
        when (val resolved = scope.resolve(requested.plain)) {
            PathScope.Resolution.Outside -> {
                throw outside()
            }

            PathScope.Resolution.Missing -> {
                throw notFound()
            }

            is PathScope.Resolution.Inside -> {
                if (isGitInternals(root.relativize(resolved.real))) throw gitInternals()
                resolved.real
            }
        }

    /** The real path of [link] when it leads to something inside [root] and outside `.git`, else null. */
    fun followInside(link: Path): Path? =
        realPathOrNull(link)?.takeIf { real ->
            scope.containsReal(real) && !isGitInternals(root.relativize(real))
        }

    private fun isGitInternals(relative: Path): Boolean = relative.any { it.toString() == GIT_FOLDER }

    companion object {
        /** The name of git's own folder, which the file routes neither list nor serve. */
        const val GIT_FOLDER = ".git"

        /**
         * The project folder at [projectPath], a session's folder.
         *
         * @param home your home folder. Neither it nor the file system root is ever served, because a session
         *   that runs there would put every file you own, keys included, on your phone.
         * @throws SessionException.Conflict when the folder is gone or is one of those two.
         */
        fun of(
            projectPath: String,
            home: Path,
        ): ProjectFolder {
            val real =
                existingFolder(projectPath) ?: throw SessionException.Conflict(
                    FileErrorCodes.NO_PROJECT,
                    "The session's project folder is not a folder on your server.",
                )
            if (real.parent == null || real == realPathOrNull(home)) {
                throw SessionException.Conflict(
                    FileErrorCodes.NO_PROJECT,
                    "Rafiq does not show files of a session that runs in $real. Start it in a project folder.",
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

        private fun outside() =
            SessionException.Forbidden(FileErrorCodes.OUTSIDE_PROJECT, "That path is outside the project folder.")

        private fun gitInternals() =
            SessionException.Forbidden(FileErrorCodes.GIT_INTERNALS, "Rafiq does not show files inside .git.")

        private fun notFound() = SessionException.NotFound(FileErrorCodes.FILE_NOT_FOUND, "Nothing is at that path.")
    }
}
