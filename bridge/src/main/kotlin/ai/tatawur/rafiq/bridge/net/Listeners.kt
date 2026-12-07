package ai.tatawur.rafiq.bridge.net

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The bound addresses a session's port may have. A listener bound anywhere else is never reached. */
enum class Binding(
    /** Where the bridge connects for a listener bound like this, as a literal. */
    val connectTo: InetAddress,
) {
    /** `127.0.0.1`. */
    LOOPBACK_V4(Loopback.V4),

    /** `0.0.0.0`. */
    ANY_V4(Loopback.V4),

    /** `::1`. */
    LOOPBACK_V6(Loopback.V6),

    /** `::`. */
    ANY_V6(Loopback.V6),
    ;

    /** True for the IPv4 bindings, which the bridge prefers to connect to when a port has both. */
    val isV4: Boolean get() = this == LOOPBACK_V4 || this == ANY_V4
}

/** The two loopback addresses, built from bytes so nothing is ever resolved. */
internal object Loopback {
    val V4: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    val V6: InetAddress = InetAddress.getByAddress(ByteArray(IPV6_BYTES).also { it[IPV6_BYTES - 1] = 1 })
}

/**
 * One listening TCP socket as a system tool reported it.
 *
 * @property pid the owning process, or null when the bridge cannot see it, as for a process of another user.
 * @property binding where it is bound, or null for any address other than loopback and the any-address.
 */
data class Listener(
    val port: Int,
    val pid: Long?,
    val binding: Binding?,
)

/**
 * The output formats of the tools that list listeners. Pure functions over text, so each format is tested against
 * a fixture of the real tool's output.
 */
object ListenerParsers {
    /**
     * Reads `lsof -nP -iTCP -sTCP:LISTEN -F ptn`: a `p<pid>` line starts a process, an `f<fd>` line starts one of its
     * files, `t` is `IPv4` or `IPv6`, and `n` is `host:port`. The type is what tells `*` on IPv4 (`0.0.0.0`) from `*`
     * on IPv6 (`::`). Lines of other fields are skipped.
     */
    fun lsof(text: String): List<Listener> {
        val found = mutableListOf<Listener>()
        var pid: Long? = null
        var type: String? = null
        for (line in text.lineSequence().filter { it.isNotEmpty() }) {
            val value = line.substring(1)
            when (line[0]) {
                'p' -> {
                    pid = value.toLongOrNull()
                    type = null
                }

                'f' -> {
                    type = null
                }

                't' -> {
                    type = value
                }

                'n' -> {
                    splitHostPort(value)?.let { (host, port) ->
                        found += Listener(port, pid, if (host == "*") anyFor(type) else bindingOf(host))
                    }
                }
            }
        }
        return found
    }

    /**
     * Reads `ss -H -ltnp`: `LISTEN recv send local peer [users:(("name",pid=1,fd=3),...)]`. A socket shared by several
     * processes lists each, and gives one [Listener] per pid. Without the users column the owner is unknown. `*` is
     * the dual-stack any-address of an IPv6 socket, and an address with `%interface` is bound to one interface.
     */
    fun ss(text: String): List<Listener> =
        text
            .lineSequence()
            .filter { it.isNotBlank() }
            .flatMap(::ssLine)
            .toList()

    private fun ssLine(line: String): List<Listener> {
        val fields = line.trim().split(WHITESPACE)
        val (host, port) =
            fields
                .getOrNull(SS_LOCAL)
                ?.takeIf { fields[0] == "LISTEN" }
                ?.let(::splitHostPort) ?: return emptyList()
        val binding = if (host == "*") Binding.ANY_V6 else bindingOf(host)
        val pids =
            SS_PID
                .findAll(fields.drop(SS_LOCAL + 1).joinToString(" "))
                .mapNotNull { it.groupValues[1].toLongOrNull() }
                .distinct()
                .toList()
        return if (pids.isEmpty()) listOf(Listener(port, null, binding)) else pids.map { Listener(port, it, binding) }
    }

    /**
     * A listening socket from `/proc/net/tcp` or `/proc/net/tcp6`, before its owner is known.
     *
     * @property inode the socket's inode, which the `/proc/<pid>/fd` links name as `socket:[inode]`.
     */
    data class ProcSocket(
        val port: Int,
        val inode: Long,
        val binding: Binding?,
    )

    /**
     * Reads `/proc/net/tcp` ([v6] false) or `/proc/net/tcp6` ([v6] true) and keeps the sockets in state `0A`, which
     * is LISTEN. Addresses are hex words in the kernel's byte [order], the port is plain hex.
     */
    fun procNetTcp(
        text: String,
        v6: Boolean,
        order: ByteOrder = ByteOrder.nativeOrder(),
    ): List<ProcSocket> =
        text
            .lineSequence()
            .drop(1)
            .map { it.trim().split(WHITESPACE) }
            .filter { it.getOrNull(PROC_STATE) == LISTEN_STATE }
            .mapNotNull { fields ->
                val local = fields[PROC_LOCAL].split(':')
                val inode = fields.getOrNull(PROC_INODE)?.toLongOrNull()
                val port = local.getOrNull(1)?.toIntOrNull(HEX)
                val address = hexAddress(local[0], v6, order)
                if (inode != null && port != null &&
                    address != null
                ) {
                    ProcSocket(port, inode, bindingOf(address))
                } else {
                    null
                }
            }.toList()

    /** The inode in the target of a `/proc/<pid>/fd` link, such as `socket:[12345]`. Null for any other file. */
    fun socketInode(linkTarget: String): Long? =
        linkTarget
            .takeIf { it.startsWith("socket:[") && it.endsWith("]") }
            ?.substring(
                SOCKET_PREFIX,
                linkTarget.length - 1,
            )?.toLongOrNull()

    private fun hexAddress(
        hex: String,
        v6: Boolean,
        order: ByteOrder,
    ): String? {
        val words = if (v6) IPV6_WORDS else 1
        val values =
            hex
                .takeIf { it.length == words * WORD_HEX }
                ?.chunked(WORD_HEX)
                ?.map { it.toLongOrNull(HEX) }
                ?.takeIf { parsed -> parsed.all { it != null } } ?: return null
        val bytes = ByteBuffer.allocate(words * Int.SIZE_BYTES)
        for (word in values.filterNotNull()) {
            bytes.put(
                ByteBuffer
                    .allocate(Int.SIZE_BYTES)
                    .order(order)
                    .putInt(word.toInt())
                    .array(),
            )
        }
        return InetAddress.getByAddress(bytes.array()).hostAddress
    }

    /**
     * Splits `host:port`, `[v6]:port` and `[v6]%iface:port`. An interface suffix stays on the host, so the host then
     * matches no binding.
     */
    private fun splitHostPort(text: String): Pair<String, Int>? {
        val match = HOST_PORT.matchEntire(text) ?: return null
        val groups = match.groups
        val bracketed = groups["v6"]?.value
        val host = if (bracketed != null) bracketed + groups["suffix"]?.value.orEmpty() else groups["plain"]?.value
        return groups["port"]?.value?.toIntOrNull()?.let { port -> host?.let { it to port } }
    }

    private fun anyFor(type: String?): Binding? =
        when (type) {
            "IPv4" -> Binding.ANY_V4
            "IPv6" -> Binding.ANY_V6
            else -> null
        }

    /**
     * Only exact spellings count, compared as strings: the bridge never resolves a name, and an address such as
     * `127.0.0.2` or one bound to an interface is not one it connects to.
     */
    internal fun bindingOf(host: String): Binding? =
        when (host.lowercase()) {
            "127.0.0.1", "::ffff:127.0.0.1" -> Binding.LOOPBACK_V4
            "0.0.0.0", "::ffff:0.0.0.0" -> Binding.ANY_V4
            "::1", "0:0:0:0:0:0:0:1" -> Binding.LOOPBACK_V6
            "::", "0:0:0:0:0:0:0:0" -> Binding.ANY_V6
            else -> null
        }

    private val WHITESPACE = Regex("\\s+")
    private val SS_PID = Regex("pid=(\\d+)")
    private val HOST_PORT = Regex("""^(?:\[(?<v6>[^]]*)](?<suffix>\S*?)|(?<plain>\S+)):(?<port>\d{1,5})$""")
    private const val SS_LOCAL = 3
    private const val PROC_LOCAL = 1
    private const val PROC_STATE = 3
    private const val PROC_INODE = 9
    private const val LISTEN_STATE = "0A"
    private const val HEX = 16
    private const val WORD_HEX = 8
    private const val IPV6_WORDS = 4
    private const val SOCKET_PREFIX = "socket:[".length
}

private const val IPV6_BYTES = 16
