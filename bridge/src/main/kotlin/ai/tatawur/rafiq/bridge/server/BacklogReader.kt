package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson

/**
 * Reads a session's events after a `seq` for `GET /sessions/{id}/events`, up to a cap per answer, so a session
 * with a long history costs the bridge and the phone a bounded amount per request. Most sessions fit in one.
 *
 * @param maxEvents the most events in one answer.
 * @param maxBytes the most encoded event JSON in one answer, in UTF-8 bytes, before compression. One event over the
 *   cap on its own still goes out alone, so the app always makes progress.
 * @param pageSize how many events to read from the log at a time.
 */
internal class BacklogReader(
    private val log: EventLog,
    private val maxEvents: Int = MAX_EVENTS,
    private val maxBytes: Long = MAX_BYTES,
    private val pageSize: Int = PAGE_SIZE,
) {
    /** The session's events after [afterSeq], oldest first, up to the caps. */
    suspend fun read(
        sessionId: String,
        afterSeq: Long,
    ): SessionBacklog {
        val events = mutableListOf<Event>()
        var bytes = 0L
        var cursor = afterSeq
        while (true) {
            val page = log.after(sessionId, cursor, pageSize)
            for (event in page) {
                val size =
                    protocolJson
                        .encodeToString(Event.serializer(), event)
                        .encodeToByteArray()
                        .size
                        .toLong()
                if (events.size == maxEvents || (events.isNotEmpty() && bytes + size > maxBytes)) {
                    return SessionBacklog(events, events.last().seq, more = true)
                }
                events += event
                bytes += size
            }
            if (page.size < pageSize) return SessionBacklog(events, events.lastOrNull()?.seq ?: afterSeq, more = false)
            cursor = page.last().seq
        }
    }

    private companion object {
        // A long day's session is a few thousand events. These caps keep one answer under a few seconds on a
        // slow mobile link once compressed, and the app asks again for the rest.
        const val MAX_EVENTS = 20_000
        const val MAX_BYTES = 8L * 1024 * 1024
        const val PAGE_SIZE = 1_000
    }
}
