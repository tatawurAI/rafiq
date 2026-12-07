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
import kotlin.time.Duration.Companion.seconds

/**
 * The [SessionPorts] of this machine, from the process table and a listing of every TCP listener, never a probe of
 * a port.
 *
 * Every session shares one snapshot of both: a look reuses the latest one when it started at most [maxAge] ago, and
 * joins one that is under way, so however many sessions are watched and sign-ins are open, `ps` and the listing tool
 * run about once per [maxAge] at most. Each session's tree and eligible ports are computed from that snapshot.
 * [check], which gates a connection, always takes a snapshot that starts after it was called. A session with no
 * root process costs nothing: no tool runs for it. When listeners cannot be listed at all, one log line names the
 * missing tool, every check answers [PortCheck.Unknown], and [watch] ends, so the relay and previews stay off
 * instead of failing.
 *
 * @param reserved Rafiq's own ports at the moment of the call. Main passes the bridge port. The hook channel and
 *   the device admin socket are Unix sockets, so they hold no TCP port.
 * @param reservedExtra more of Rafiq's own ports, joined to [reserved] on every call. This is where the preview slot
 *   ports go.
 * @param io runs the blocking tools.
 * @param maxAge how old a shared snapshot may be for [watch] and [ports].
 * @param nanos a monotonic clock in nanoseconds, for the age of a snapshot.
 */
@Suppress("LongParameterList") // Each tool and clock is replaceable, so tests drive every path.
internal class SystemSessionPorts(
    private val roots: SessionRoots,
    reserved: () -> Set<Int>,
    reservedExtra: () -> Set<Int> = { emptySet() },
    private val processes: ProcessSource = PsProcessSource(),
    private val listeners: ListenerSource = ListenerSource.forThisSystem(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val interval: Duration = SessionPorts.POLL_INTERVAL,
    maxAge: Duration = SNAPSHOT_MAX_AGE,
    nanos: () -> Long = System::nanoTime,
) : SessionPorts {
    private val unavailable = AtomicBoolean(false)
    private val reserved: () -> Set<Int> = { reserved() + reservedExtra() }

    /** The machine's processes and listeners, null for a table that could not be read. */
    private class Snapshot(
        val table: Map<Long, ProcessEntry>?,
        val listing: ListenerSnapshot?,
    )

    private val snapshots =
        SharedLook(maxAge, nanos) {
            withContext(io) {
                val table = processes.table()
                // Every process of the machine, so one listing serves every session. A source that looks up owners
                // per process reports each holder of a socket, so a socket shared with any process outside a session
                // keeps that port out of it, as with the other tools.
                Snapshot(table, table?.let { listeners.list(it.keys) })
            }
        }

    override val listable: Boolean get() = !unavailable.get()

    override suspend fun ports(sessionId: String): List<SessionPort> =
        when (val look = look(sessionId, fresh = true)) {
            is Look.Seen -> look.eligible()
            else -> emptyList()
        }

    override suspend fun check(
        sessionId: String,
        port: Int,
    ): PortCheck {
        if (port < SessionPorts.MIN_PORT || port in reserved()) return PortCheck.Reserved
        return when (val look = look(sessionId, fresh = true)) {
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
                    when (val look = look(sessionId, fresh = false)) {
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

    /** The session as the latest snapshot shows it, or, when [fresh], as one taken after this call shows it. */
    private suspend fun look(
        sessionId: String,
        fresh: Boolean,
    ): Look {
        val rootPids = if (fresh) roots.of(sessionId) else roots.recent(sessionId)
        if (rootPids.isEmpty()) return Look.NoProcess
        val snapshot = snapshots.get(fresh)
        val table = snapshot.table
        val tree = table?.let { ProcessTree.descendants(rootPids, it) }
        return when {
            table == null || tree == null -> Look.Failed
            tree.isEmpty() -> Look.NoProcess
            else -> seen(tree, table, snapshot.listing ?: ListenerSnapshot.Failed)
        }
    }

    private fun seen(
        tree: Set<Long>,
        table: Map<Long, ProcessEntry>,
        listing: ListenerSnapshot,
    ): Look =
        when (listing) {
            is ListenerSnapshot.Listed -> {
                Look.Seen(tree, listing.listeners, tree.associateWith { table[it]?.command.orEmpty() }, reserved())
            }

            ListenerSnapshot.Failed -> {
                Look.Failed
            }

            is ListenerSnapshot.Unavailable -> {
                if (unavailable.compareAndSet(false, true)) {
                    logger.warn(
                        "Cannot list listening TCP ports: {} is missing. The sign-in relay and live previews are off.",
                        listing.missing,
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

        /** Half of [SessionPorts.POLL_INTERVAL], so each watch still sees a new snapshot on every poll. */
        val SNAPSHOT_MAX_AGE = 1.seconds
    }
}
