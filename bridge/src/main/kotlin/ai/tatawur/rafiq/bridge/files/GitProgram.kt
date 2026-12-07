package ai.tatawur.rafiq.bridge.files

import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The git program, found once when the bridge starts: the first `git` in [pathVariable] that is an executable
 * file. Empty and relative entries are skipped, so a `.` in `PATH` cannot make the bridge run a `git` that a
 * project folder holds. Null when there is none.
 */
fun findGit(pathVariable: String? = System.getenv("PATH")): Path? =
    pathVariable
        .orEmpty()
        .split(File.pathSeparatorChar)
        .asSequence()
        .mapNotNull { entry ->
            try {
                Path.of(entry).takeIf { entry.isNotEmpty() && it.isAbsolute }?.resolve("git")
            } catch (_: InvalidPathException) {
                null
            }
        }.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
