package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.files.ProcessOutcome
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads the working folders of processes, so a port's label can name the project it serves (ADR 0019). Blocks the
 * caller. Nothing here sends a byte to a port or reads a file inside the folder.
 */
fun interface ProcessCwds {
    /**
     * The working folder of each of [pids] that could be read, by pid. A process that cannot be read is left out.
     * Null when this attempt failed as a whole, such as a tool that timed out, so asking again may work.
     */
    fun cwds(pids: Set<Long>): Map<Long, String>?

    companion object {
        /** `lsof` on macOS, `/proc/<pid>/cwd` on Linux, and nothing elsewhere. */
        fun forThisSystem(osName: String = System.getProperty("os.name").orEmpty()): ProcessCwds {
            val os = osName.lowercase()
            return when {
                "mac" in os || "darwin" in os -> LsofCwds()
                "linux" in os -> ProcCwds()
                else -> ProcessCwds { emptyMap() }
            }
        }
    }
}

/**
 * Working folders from one `lsof -a -p <pid,...> -d cwd -Fn` for every pid asked about, with the limits and clean
 * environment of the other listing tools. lsof exits 1 when a pid has exited, and still lists the others. A run that
 * times out, does not start, overflows or fails otherwise is null, so the ports are asked about again.
 *
 * @param lsof the absolute path of `lsof`, or null when this machine has none, which reads nothing.
 */
internal class LsofCwds(
    private val lsof: String? = locateTool(LSOF_PATHS),
    private val run: (List<String>) -> ProcessOutcome = ::runTool,
) : ProcessCwds {
    override fun cwds(pids: Set<Long>): Map<Long, String>? {
        // No lsof on this machine: no attempt will ever work, so the answer is final.
        if (lsof == null || pids.isEmpty()) return emptyMap()
        val outcome = run(listOf(lsof, "-a", "-p", pids.sorted().joinToString(","), "-d", "cwd", "-Fn"))
        return (outcome as? ProcessOutcome.Finished)
            ?.takeIf { !it.overflowed && it.exit in 0..1 }
            ?.let { Folders.parseLsof(it.out.toString(Charsets.UTF_8)) }
            ?.filterKeys { it in pids }
    }
}

/**
 * Working folders from the `/proc/<pid>/cwd` links, on Linux. A process the bridge may not look into is left out.
 *
 * @param root the proc file system, a folder of fixtures in tests.
 */
internal class ProcCwds(
    private val root: Path = Path.of("/proc"),
) : ProcessCwds {
    override fun cwds(pids: Set<Long>): Map<Long, String> =
        pids
            .mapNotNull { pid ->
                try {
                    pid to Files.readSymbolicLink(root.resolve("$pid/cwd")).toString()
                } catch (_: IOException) {
                    // The process exited, or it is not ours to look into.
                    null
                } catch (_: SecurityException) {
                    null
                }
            }.toMap()
}

/** Pure helpers for working folders, so fixtures can drive them. */
object Folders {
    /**
     * Reads `lsof -Fn` output: a `p<pid>` line starts a process, and its `n<path>` line is the folder. Other lines,
     * such as `f` for the descriptor, are skipped.
     */
    fun parseLsof(text: String): Map<Long, String> {
        val found = LinkedHashMap<Long, String>()
        var pid: Long? = null
        for (line in text.lineSequence()) {
            when {
                line.startsWith('p') -> pid = line.drop(1).toLongOrNull()
                line.startsWith('n') && line.length > 1 -> pid?.let { found.putIfAbsent(it, line.drop(1)) }
            }
        }
        return found
    }

    /**
     * The last part of [cwd], or null when it names nothing useful: an empty path, the root folder, or [home], which
     * a server started from a shell's default folder would otherwise show. Only absolute paths are named.
     */
    fun name(
        cwd: String,
        home: String?,
    ): String? {
        val folder = cwd.trimEnd('/')
        val homeFolder = home?.trimEnd('/')
        return when {
            !cwd.startsWith('/') || folder.isEmpty() -> null
            homeFolder != null && homeFolder.isNotEmpty() && folder == homeFolder -> null
            else -> folder.substringAfterLast('/').ifEmpty { null }
        }
    }
}
