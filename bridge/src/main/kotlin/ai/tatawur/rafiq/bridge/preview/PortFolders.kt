package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.Folders
import ai.tatawur.rafiq.bridge.net.ProcessCwds
import ai.tatawur.rafiq.bridge.net.SessionPort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The folder each port's process runs in, for its label (ADR 0019). A port is looked up until the tool answers, keyed
 * by its pid and port, and that answer is kept, a process the answer left out too, so the two-second poll does not
 * run a tool for ports it has seen. A lookup that failed as a whole, such as a tool that timed out, is tried again on
 * a later call, at most [MAX_TRIES] times per port, and the port then has no folder. The ports still unknown in one
 * call are looked up together, in one run of the tool.
 *
 * @param home the user's home folder, which is never named: a server started from a shell's default folder would
 *   show it.
 * @param io runs the blocking lookup.
 */
class PortFolders(
    private val cwds: ProcessCwds,
    private val home: String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class Key(
        val pid: Long,
        val port: Int,
    )

    private val lock = Any()

    private val known = bounded<String?>()

    // Failed lookups so far of ports not in [known].
    private val failures = bounded<Int>()

    /** Looks up the folders of [ports] not known yet. */
    suspend fun learn(ports: List<SessionPort>) {
        val fresh = synchronized(lock) { ports.filter { Key(it.pid, it.port) !in known } }
        if (fresh.isEmpty()) return
        val found = withContext(io) { cwds.cwds(fresh.map { it.pid }.toSet()) }
        synchronized(lock) {
            for (port in fresh) {
                val key = Key(port.pid, port.port)
                if (found != null) {
                    known[key] = found[port.pid]?.let { Folders.name(it, home) }
                    failures.remove(key)
                    continue
                }
                val tries = (failures[key] ?: 0) + 1
                if (tries >= MAX_TRIES) {
                    known[key] = null
                    failures.remove(key)
                } else {
                    failures[key] = tries
                }
            }
        }
    }

    // Oldest first, so a full map drops the port looked at least recently.
    private fun <V> bounded(): LinkedHashMap<Key, V> =
        object : LinkedHashMap<Key, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, V>?) = size > MAX_KNOWN
        }

    /** The folder of [port] as [learn] found it, or null when it was not found or not looked up. */
    fun folder(port: SessionPort): String? = synchronized(lock) { known[Key(port.pid, port.port)] }

    companion object {
        /** How many ports are remembered. More than any machine has listening at once. */
        const val MAX_KNOWN = 1024

        /** How many failed lookups a port gets before it is shown with no folder. */
        const val MAX_TRIES = 3

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** Names no folder, for tests and machines where folders cannot be read. */
        val NONE = PortFolders({ emptyMap() }, null, Dispatchers.Unconfined)

        /** This machine's folders, through `lsof` or `/proc`, with the user's home left out. */
        fun forThisSystem(): PortFolders = PortFolders(ProcessCwds.forThisSystem(), System.getProperty("user.home"))
    }
}
