package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.files.ProcessOutcome
import ai.tatawur.rafiq.bridge.files.runCapped
import ai.tatawur.rafiq.bridge.tmux.cleanEnvironment
import java.io.IOException
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** What one attempt to list the machine's TCP listeners gave. */
sealed interface ListenerSnapshot {
    /** Every listener the tool could see. */
    data class Listed(
        val listeners: List<Listener>,
    ) : ListenerSnapshot

    /** This attempt failed, for example by timing out. The next one may work. */
    data object Failed : ListenerSnapshot

    /** No tool for it exists on this machine, so no attempt will ever work. [missing] names what is missing. */
    data class Unavailable(
        val missing: String,
    ) : ListenerSnapshot
}

/** Lists the machine's TCP listeners with their owners. Blocks the caller. */
fun interface ListenerSource {
    /**
     * Lists the listeners. [tree] is the processes whose sockets matter: a source that has to look up owners one
     * process at a time looks only at these, and reports every other listener with an unknown owner.
     */
    fun list(tree: Set<Long>): ListenerSnapshot

    companion object {
        /** `lsof` on macOS, `ss` and then `/proc` on Linux, and nothing elsewhere. */
        fun forThisSystem(osName: String = System.getProperty("os.name").orEmpty()): ListenerSource {
            val os = osName.lowercase()
            return when {
                "mac" in os || "darwin" in os -> LsofListeners()
                "linux" in os -> LinuxListeners()
                else -> ListenerSource { ListenerSnapshot.Unavailable("a way to list ports on $osName") }
            }
        }
    }
}

/** Reads the process table. Blocks the caller. */
fun interface ProcessSource {
    /** Every process by pid, or null when the table could not be read this time. */
    fun table(): Map<Long, ProcessEntry>?
}

/**
 * The process table from one `ps -A -o pid=,ppid=,comm=`. `-A` means every process on both macOS and Linux.
 *
 * @param ps the absolute path of `ps`, or null when this machine has none, which reads no table.
 */
internal class PsProcessSource(
    private val ps: String? = locateTool(PS_PATHS),
    private val run: (List<String>) -> ProcessOutcome = ::runTool,
) : ProcessSource {
    override fun table(): Map<Long, ProcessEntry>? =
        (ps?.let { run(listOf(it, "-A", "-o", "pid=,ppid=,comm=")) } as? ProcessOutcome.Finished)
            ?.takeIf { it.exit == 0 && !it.overflowed }
            ?.let { ProcessTree.parse(it.out.toString(Charsets.UTF_8)) }
}

/**
 * Listeners from `lsof -nP -iTCP -sTCP:LISTEN -F ptn`, for macOS. `-n` and `-P` keep lsof from resolving names
 * and ports. lsof exits 1 when it finds nothing, which is an empty list, not a failure.
 *
 * @param lsof the absolute path of `lsof`, or null when this machine has none.
 */
internal class LsofListeners(
    private val lsof: String? = locateTool(LSOF_PATHS),
    private val run: (List<String>) -> ProcessOutcome = ::runTool,
) : ListenerSource {
    override fun list(tree: Set<Long>): ListenerSnapshot =
        when (val outcome = lsof?.let { run(listOf(it, "-nP", "-iTCP", "-sTCP:LISTEN", "-F", "ptn")) }) {
            null,
            ProcessOutcome.NotStarted,
            -> {
                ListenerSnapshot.Unavailable("lsof")
            }

            ProcessOutcome.TimedOut -> {
                ListenerSnapshot.Failed
            }

            is ProcessOutcome.Finished -> {
                if (outcome.overflowed || outcome.exit !in 0..1) {
                    ListenerSnapshot.Failed
                } else {
                    ListenerSnapshot.Listed(ListenerParsers.lsof(outcome.out.toString(Charsets.UTF_8)))
                }
            }
        }
}

/**
 * Listeners on Linux: `ss -H -ltnp`, and when `ss` is missing or does not work, `/proc/net/tcp` and
 * `/proc/net/tcp6` with the owners found in `/proc/<pid>/fd`.
 *
 * @param ss the absolute path of `ss`, or null when this machine has none.
 */
internal class LinuxListeners(
    private val ss: String? = locateTool(SS_PATHS),
    private val run: (List<String>) -> ProcessOutcome = ::runTool,
    private val proc: ProcListeners = ProcListeners(),
) : ListenerSource {
    override fun list(tree: Set<Long>): ListenerSnapshot {
        val ss = fromSs()
        if (ss is ListenerSnapshot.Listed) return ss
        return when (val fallback = proc.list(tree)) {
            is ListenerSnapshot.Unavailable -> {
                if (ss is ListenerSnapshot.Unavailable) ListenerSnapshot.Unavailable("ss and /proc/net/tcp") else ss
            }

            else -> {
                fallback
            }
        }
    }

    private fun fromSs(): ListenerSnapshot =
        when (val outcome = ss?.let { run(listOf(it, "-H", "-ltnp")) }) {
            null,
            ProcessOutcome.NotStarted,
            -> {
                ListenerSnapshot.Unavailable("ss")
            }

            ProcessOutcome.TimedOut -> {
                ListenerSnapshot.Failed
            }

            is ProcessOutcome.Finished -> {
                if (outcome.overflowed || outcome.exit != 0) {
                    ListenerSnapshot.Failed
                } else {
                    ListenerSnapshot.Listed(ListenerParsers.ss(outcome.out.toString(Charsets.UTF_8)))
                }
            }
        }
}

/**
 * Listeners from `/proc/net/tcp` and `/proc/net/tcp6`. The kernel lists sockets by inode, so owners come from the
 * `fd` links of the processes asked about only, and a process the bridge may not look into holds nothing it can see.
 * A socket held by several processes gives one [Listener] per holder, as `ss` does. A listener no process asked
 * about holds has an unknown owner, which makes its port someone else's.
 *
 * @param root the proc file system, a folder of fixtures in tests.
 * @param order the byte order of the kernel's address words, which is the machine's own.
 */
internal class ProcListeners(
    private val root: Path = Path.of("/proc"),
    private val order: ByteOrder = ByteOrder.nativeOrder(),
) : ListenerSource {
    override fun list(tree: Set<Long>): ListenerSnapshot {
        val v4 = readCapped(root.resolve("net/tcp")) ?: return ListenerSnapshot.Unavailable("/proc/net/tcp")
        // A kernel without IPv6 has no tcp6, which means no IPv6 listeners.
        val v6 = readCapped(root.resolve("net/tcp6")).orEmpty()
        return if (v4.length >= MAX_OUTPUT_BYTES || v6.length >= MAX_OUTPUT_BYTES) {
            ListenerSnapshot.Failed
        } else {
            ListenerSnapshot.Listed(listeners(v4, v6, tree))
        }
    }

    private fun listeners(
        v4: String,
        v6: String,
        tree: Set<Long>,
    ): List<Listener> {
        val sockets =
            ListenerParsers.procNetTcp(v4, v6 = false, order) + ListenerParsers.procNetTcp(v6, v6 = true, order)
        val holders = HashMap<Long, MutableList<Long>>()
        for (pid in tree.sorted()) {
            for (inode in socketInodes(pid).distinct()) holders.getOrPut(inode) { mutableListOf() } += pid
        }
        return sockets.flatMap { socket ->
            holders[socket.inode]?.map { Listener(socket.port, it, socket.binding) }
                ?: listOf(Listener(socket.port, null, socket.binding))
        }
    }

    private fun socketInodes(pid: Long): List<Long> =
        try {
            Files.list(root.resolve("$pid/fd")).use { links ->
                links
                    .toList()
                    .mapNotNull { link ->
                        runCatching { Files.readSymbolicLink(link).toString() }
                            .getOrNull()
                            ?.let(ListenerParsers::socketInode)
                    }
            }
        } catch (_: IOException) {
            // The process exited, or it is not ours to look into: it holds nothing we can see.
            emptyList()
        }

    private fun readCapped(file: Path): String? =
        try {
            Files.newInputStream(file).use { it.readNBytes(MAX_OUTPUT_BYTES).toString(Charsets.UTF_8) }
        } catch (_: IOException) {
            null
        }
}

/**
 * Runs a listing tool with no shell, the clean environment of the bridge's other tools, a fixed locale so the
 * output does not change with the user's language, and the limits of ADR 0015: 3 seconds and 1 MiB of output.
 */
internal fun runTool(command: List<String>): ProcessOutcome =
    runCapped(command, Path.of("/"), MAX_OUTPUT_BYTES, TOOL_TIMEOUT) { environment ->
        cleanEnvironment(environment)
        environment["LC_ALL"] = "C"
    }

/**
 * The first of [candidates] that is an executable file, or null when none is. The bridge runs its listing tools by
 * absolute path, found once at start, so a directory early on `PATH` cannot stand in for them.
 */
internal fun locateTool(
    candidates: List<String>,
    isExecutable: (Path) -> Boolean = Files::isExecutable,
): String? = candidates.firstOrNull { isExecutable(Path.of(it)) }

internal val PS_PATHS = listOf("/bin/ps", "/usr/bin/ps")
internal val LSOF_PATHS = listOf("/usr/sbin/lsof", "/usr/bin/lsof", "/sbin/lsof")
internal val SS_PATHS = listOf("/usr/bin/ss", "/bin/ss", "/usr/sbin/ss", "/sbin/ss")

private const val MAX_OUTPUT_BYTES = 1024 * 1024
private val TOOL_TIMEOUT = 3.seconds
