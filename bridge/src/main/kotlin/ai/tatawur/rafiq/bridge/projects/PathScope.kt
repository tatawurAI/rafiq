package ai.tatawur.rafiq.bridge.projects

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Keeps a path taken from a request inside a set of folders. The project picker uses it with the roots from
 * `RAFIQ_PROJECT_ROOTS`, and the file routes with one session's project folder.
 *
 * A path is checked twice. Its plain form, with `..` folded away, must lie under a root before the disk is read,
 * so a path outside every root is refused the same way whether it exists or not. Then its real path, with every
 * symlink followed, must lie under a root's real path, so a link inside a root that points out of it is refused
 * too.
 *
 * @param roots the folders, as absolute paths.
 */
internal class PathScope(
    roots: List<Path>,
) {
    private val roots = roots.map { it.toAbsolutePath().normalize() }

    /** Where a path from a request leads. */
    sealed interface Resolution {
        /** Inside a root, at [real], the path with every symlink followed. */
        data class Inside(
            val real: Path,
        ) : Resolution

        /** Its plain form is inside a root, but nothing is there, or a link on the way leads nowhere. */
        data object Missing : Resolution

        /** Outside every root, before or after following symlinks. */
        data object Outside : Resolution
    }

    /** Resolves [plain], an absolute path with `..` already folded away. */
    fun resolve(plain: Path): Resolution {
        val realRoots = realRoots()
        // Checked before the disk is touched, so a path outside the roots reveals nothing about what exists.
        if ((roots + realRoots).none(plain::startsWith)) return Resolution.Outside
        val real = realPathOrNull(plain)
        return when {
            real == null -> Resolution.Missing
            realRoots.any(real::startsWith) -> Resolution.Inside(real)
            else -> Resolution.Outside
        }
    }

    /** True when [real], a path with every symlink already followed, is under a root as it is on disk now. */
    fun containsReal(real: Path): Boolean = realRoots().any(real::startsWith)

    /** The roots as they are on disk now. A root that is gone, or is not a folder, is left out. */
    fun realRoots(): List<Path> = roots.mapNotNull { root -> realPathOrNull(root)?.takeIf { Files.isDirectory(it) } }
}

/** [path] with every symlink followed, or null when it does not exist or a link on the way is broken or loops. */
internal fun realPathOrNull(path: Path): Path? =
    try {
        path.toRealPath()
    } catch (_: IOException) {
        null
    }
