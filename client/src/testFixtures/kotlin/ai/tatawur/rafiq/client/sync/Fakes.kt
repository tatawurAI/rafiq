package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// In-memory ports for the sync tests, here so :android can wire a screen to the real repository. They hold state
// and nothing else, so a test reads as the conditions it sets up.

class FakeConditions(
    network: Boolean = true,
    foreground: Boolean = true,
) : AppConditions {
    val visible = MutableStateFlow(foreground)
    override val foreground: StateFlow<Boolean> = visible
    val network = MutableStateFlow(network)
    override val networkAvailable: StateFlow<Boolean> = this.network
}

@Suppress("TooManyFunctions") // One function per EventStore port it fakes.
class InMemoryEventStore : EventStore {
    /** When set, [append] and [appendAll] throw it, as a full or broken disk does. Reads still work. */
    var failAppends: Throwable? = null

    private val events = sortedMapOf<Pair<String, Long>, Event>(compareBy({ it.first }, { it.second }))
    private var summaries = emptyList<SessionSummary>()

    // The fold snapshots, the most recently written last, as the app's cache keeps them.
    private val snapshots = LinkedHashMap<String, StoredSnapshot>()

    /** How many fold snapshots were written, to tell a write that happened from one that was skipped. */
    var snapshotWrites = 0
        private set

    override suspend fun snapshot(sessionId: String): StoredSnapshot? = snapshots[sessionId]

    override suspend fun putSnapshot(
        snapshot: StoredSnapshot,
        limits: SnapshotLimits,
    ) {
        snapshotWrites++
        snapshots.remove(snapshot.sessionId)
        if (snapshot.bytes.size > limits.bytes || (snapshot.sessionId to snapshot.lastSeq) !in events) return
        snapshots[snapshot.sessionId] = snapshot
        limits
            .over(snapshots.values.reversed().map { it.sessionId to it.bytes.size.toLong() })
            .forEach { snapshots.remove(it) }
    }

    /** Loses the cached events of [sessionId] after [afterSeq] and nothing else, as a damaged cache might. */
    fun loseEvents(
        sessionId: String,
        afterSeq: Long = 0,
    ) {
        events.keys.removeAll { it.first == sessionId && it.second > afterSeq }
    }

    override suspend fun forgetSnapshot(sessionId: String) {
        snapshots.remove(sessionId)
    }

    override suspend fun events(sessionId: String) = events.values.filter { it.sessionId == sessionId }

    override suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<Event> =
        events
            .subMap(sessionId to afterSeq + 1, sessionId to Long.MAX_VALUE)
            .values
            .take(limit)

    override suspend fun append(event: Event) {
        failAppends?.let { throw it }
        events[event.sessionId to event.seq] = event
    }

    override suspend fun appendAll(events: List<Event>) {
        failAppends?.let { throw it }
        events.forEach { append(it) }
    }

    override suspend fun forgetSession(sessionId: String) {
        events.keys.removeAll { it.first == sessionId }
        snapshots.remove(sessionId)
    }

    override suspend fun summaries() = summaries

    override suspend fun replaceSummaries(summaries: List<SessionSummary>) {
        this.summaries = summaries
    }

    override suspend fun clear() {
        events.clear()
        snapshots.clear()
        summaries = emptyList()
    }
}

fun pairedWith(token: String = "test-token") =
    MutableStateFlow<BridgeCredentials?>(BridgeCredentials("https://bridge.example.ts.net", token))
