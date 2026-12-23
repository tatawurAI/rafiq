package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.client.sync.EventStore
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson

/** The [EventStore] the app uses, over [CacheDatabase]. Rows that no longer parse are skipped. */
@Suppress("TooManyFunctions") // One function per EventStore port, and two small codecs beside them.
class RoomEventStore(
    private val dao: CacheDao,
) : EventStore {
    // Every seq is 1 or more, so the events after 0 are all of them.
    override suspend fun events(sessionId: String): List<Event> = eventsAfter(sessionId, 0)

    override suspend fun eventsAfter(
        sessionId: String,
        afterSeq: Long,
    ): List<Event> = dao.eventsAfter(sessionId, afterSeq).mapNotNull { it.toEvent() }

    override suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<Event> = dao.eventsPage(sessionId, afterSeq, limit).mapNotNull { it.toEvent() }

    private fun EventRow.toEvent(): Event? =
        decodeOrNull(payloadJson) {
            Event(sessionId, seq, timestampMs, protocolJson.decodeFromString(EventPayload.serializer(), it))
        }

    override suspend fun lastSeq(sessionId: String): Long = dao.lastSeq(sessionId) ?: 0

    override suspend fun forgetSession(sessionId: String) = dao.deleteEvents(sessionId)

    override suspend fun append(event: Event) {
        dao.putEvent(event.toRow())
    }

    override suspend fun appendAll(events: List<Event>) {
        if (events.isNotEmpty()) dao.putEvents(events.map { it.toRow() })
    }

    private fun Event.toRow() =
        EventRow(
            sessionId = sessionId,
            seq = seq,
            timestampMs = timestampMs,
            payloadJson = protocolJson.encodeToString(EventPayload.serializer(), payload),
        )

    override suspend fun summaries(): List<SessionSummary> =
        dao.summaries().mapNotNull { row ->
            decodeOrNull(row.summaryJson) { protocolJson.decodeFromString(SessionSummary.serializer(), it) }
        }

    override suspend fun replaceSummaries(summaries: List<SessionSummary>) {
        dao.replaceSummaries(
            summaries.map { SummaryRow(it.session.id, protocolJson.encodeToString(SessionSummary.serializer(), it)) },
        )
    }

    override suspend fun clear() = dao.clear()

    private inline fun <T> decodeOrNull(
        json: String,
        decode: (String) -> T,
    ): T? =
        try {
            decode(json)
        } catch (_: IllegalArgumentException) {
            // SerializationException is an IllegalArgumentException. A skipped event leaves a gap, and the
            // fold stops before it, so the socket replays it from the bridge.
            null
        }
}
