package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/**
 * The [SessionPorts] of this machine: one process-table snapshot and one listener listing per look, never a probe
 * of a port.
 *
 * A session with no root process costs nothing: no tool runs for it. When listeners cannot be listed at all, one
 * log line names the missing tool, every check answers [PortCheck.Unknown], and [watch] ends, so the relay and
 * previews stay off instead of failing.
 *
 * @param reserved Rafiq's own ports at the moment of the call. Main passes the bridge port. The hook channel and
 *   the device admin socket are Unix sockets, so they hold no TCP port.
 * @param reservedExtra more of Rafiq's own ports, joined to [reserved] on every call. This is where the preview slot
 *   ports go.
 * @param io runs the blocking tools.
 */
internal class SystemSessionPorts(
    private val roots: SessionRoots,
    reserved: () -> Set<Int>,
    reservedExtra: () -> Set<Int> = { emptySet() },
    private val processes: ProcessSource = PsProcessSource(),
    private val listeners: ListenerSource = ListenerSource.forThisSystem(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val interval: Duration = SessionPorts.POLL_INTERVAL,
) : SessionPorts {
    private val warned = AtomicBoolean(false)
    private val reserved: () -> Set<Int> = { reserved() + reservedExtra() }

    override suspend fun ports(sessionId: String): List<SessionPort> =
        when (val look = look(sessionId)) {
            is Look.Seen -> look.eligible()
            else -> emptyList()
        }

    override suspend fun check(
        sessionId: String,
        port: Int,
    ): PortCheck {
        if (port < SessionPorts.MIN_PORT || port in reserved()) return PortCheck.Reserved
        return when (val look = look(sessionId)) {
            is Look.Seen -> Eligibility.check(port, look.listeners, look.tree, look.commands, reserved())
            else -> PortCheck.Unknown
        }
    }

    override fun watch(sessionId: String): Flow<List<SessionPort>> =
        flow {
            val debounce = PortDebounce()
            var polls = 0
            var last: List<SessionPort>? = null
            while (true) {
                val observed =
                    when (val look = look(sessionId)) {
                        Look.Unavailable -> return@flow

                        // A failed listing says nothing about the ports, so it neither adds nor removes one.
                        Look.Failed -> null

                        Look.NoProcess -> emptyList()

                        is Look.Seen -> look.eligible()
                    }
                if (observed != null) {
                    val stable = debounce.update(observed)
                    polls++
                    if (polls >= 2 && stable != last) {
                        last = stable
                        emit(stable)
                    }
                }
                delay(interval)
            }
        }

    private suspend fun look(sessionId: String): Look {
        val rootPids = roots.of(sessionId)
        if (rootPids.isEmpty()) return Look.NoProcess
        return withContext(io) {
            val table = processes.table()
            val tree = table?.let { ProcessTree.descendants(rootPids, it) }
            when {
                table == null || tree == null -> Look.Failed
                tree.isEmpty() -> Look.NoProcess
                else -> seen(tree, table)
            }
        }
    }

    private fun seen(
        tree: Set<Long>,
        table: Map<Long, ProcessEntry>,
    ): Look =
        when (val snapshot = listeners.list(tree)) {
            is ListenerSnapshot.Listed -> {
                Look.Seen(tree, snapshot.listeners, tree.associateWith { table[it]?.command.orEmpty() }, reserved())
            }

            ListenerSnapshot.Failed -> {
                Look.Failed
            }

            is ListenerSnapshot.Unavailable -> {
                if (warned.compareAndSet(false, true)) {
                    logger.warn(
                        "Cannot list listening TCP ports: {} is missing. The sign-in relay and live previews are off.",
                        snapshot.missing,
                    )
                }
                Look.Unavailable
            }
        }

    private sealed interface Look {
        class Seen(
            val tree: Set<Long>,
            val listeners: List<Listener>,
            val commands: Map<Long, String>,
            val reserved: Set<Int>,
        ) : Look {
            fun eligible(): List<SessionPort> = Eligibility.ports(listeners, tree, commands, reserved)
        }

        data object NoProcess : Look

        data object Failed : Look

        data object Unavailable : Look
    }

    private companion object {
        val logger = LoggerFactory.getLogger(SystemSessionPorts::class.java)
    }
}
