package ai.tatawur.rafiq.bridge.net

/**
 * One row of the process table.
 *
 * @property command the executable's name, without its folder. Untrusted: any process can pick its own name.
 */
data class ProcessEntry(
    val pid: Long,
    val parentPid: Long,
    val command: String,
)

/** Process-table parsing and the session tree, as pure functions so fixtures can drive them. */
object ProcessTree {
    /** How many generations below a root still count. Deeper processes are left out. */
    const val MAX_DEPTH = 64

    /** The most processes one session's tree holds. The rest are left out. */
    const val MAX_PROCESSES = 4096

    /**
     * Reads the output of `ps -A -o pid=,ppid=,comm=`. A line that is not two numbers and a name is skipped. On macOS
     * `comm` is the executable's path, which may hold spaces, so everything after the second number is the name.
     */
    fun parse(text: String): Map<Long, ProcessEntry> =
        text
            .lineSequence()
            .mapNotNull(::parseLine)
            .associateBy { it.pid }

    private fun parseLine(line: String): ProcessEntry? {
        val parts = line.trim().split(WHITESPACE, limit = FIELDS)
        val pid = parts.getOrNull(0)?.toLongOrNull()
        val parentPid = parts.getOrNull(1)?.toLongOrNull()
        val name = parts.getOrNull(2)?.trim()?.substringAfterLast('/')
        return if (pid != null && parentPid != null && !name.isNullOrEmpty()) {
            ProcessEntry(pid, parentPid, name)
        } else {
            null
        }
    }

    /**
     * The pids of [roots] and every process below them in [table], at most [MAX_DEPTH] generations deep and at most
     * [MAX_PROCESSES] in all. A root that is not in [table] has exited and is left out with everything it had. A
     * process that re-parented itself to pid 1 is not below any root, so it is not seen.
     */
    fun descendants(
        roots: Set<Long>,
        table: Map<Long, ProcessEntry>,
    ): Set<Long> {
        val children = HashMap<Long, MutableList<Long>>()
        for (entry in table.values) {
            // A process listed as its own parent (pid 0 on some systems) would loop.
            if (entry.pid != entry.parentPid) children.getOrPut(entry.parentPid) { mutableListOf() } += entry.pid
        }
        val found = LinkedHashSet<Long>()
        var generation = roots.filter { it in table }.sorted()
        var depth = 0
        while (generation.isNotEmpty() && depth <= MAX_DEPTH) {
            val next = mutableListOf<Long>()
            for (pid in generation) {
                if (found.size >= MAX_PROCESSES) return found
                if (found.add(pid)) next += children[pid].orEmpty()
            }
            generation = next
            depth++
        }
        return found
    }

    private val WHITESPACE = Regex("\\s+")
    private const val FIELDS = 3
}
