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

class InMemoryEventStore : EventStore {
    /** When set, [append] and [appendAll] throw it, as a full or broken disk does. Reads still work. */
    var failAppends: Throwable? = null

    private val events = sortedMapOf<Pair<String, Long>, Event>(compareBy({ it.first }, { it.second }))
    private var summaries = emptyList<SessionSummary>()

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
    }

    override suspend fun summaries() = summaries

    override suspend fun replaceSummaries(summaries: List<SessionSummary>) {
        this.summaries = summaries
    }

    override suspend fun clear() {
        events.clear()
        summaries = emptyList()
    }
}

fun pairedWith(token: String = "test-token") =
    MutableStateFlow<BridgeCredentials?>(BridgeCredentials("https://bridge.example.ts.net", token))
