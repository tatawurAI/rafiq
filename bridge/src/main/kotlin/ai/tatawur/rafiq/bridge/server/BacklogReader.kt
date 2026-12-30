package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.store.StoredEvent
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog

/**
 * Reads a session's events after a `seq` for `GET /sessions/{id}/events`, up to a cap per answer, so a session
 * with a long history costs the bridge and the phone a bounded amount per request. Most sessions fit in one.
 *
 * An event's size is its stored payload JSON plus [ENVELOPE_BYTES] for the fields around it, so no event is encoded
 * just to be measured, and the payloads are decoded here, off the database thread.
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
            val page = log.storedAfter(sessionId, cursor, pageSize)
            for (stored in page) {
                val size = sizeOf(stored)
                if (events.size == maxEvents || (events.isNotEmpty() && bytes + size > maxBytes)) {
                    return SessionBacklog(events, events.last().seq, more = true)
                }
                events += stored.decode()
                bytes += size
            }
            if (page.size < pageSize) return SessionBacklog(events, events.lastOrNull()?.seq ?: afterSeq, more = false)
            cursor = page.last().seq
        }
    }

    /** At least the UTF-8 size of the event as the answer encodes it. */
    private fun sizeOf(stored: StoredEvent): Long =
        stored.payloadJson.utf8Size() + stored.sessionId.utf8Size() + ENVELOPE_BYTES

    private companion object {
        // A long day's session is a few thousand events. These caps keep one answer under a few seconds on a
        // slow mobile link once compressed, and the app asks again for the rest.
        const val MAX_EVENTS = 20_000
        const val MAX_BYTES = 8L * 1024 * 1024
        const val PAGE_SIZE = 1_000

        /**
         * The event's own fields around the payload and the session id: `{"session_id":"","seq":,"ts_ms":,
         * "payload":}` is 44 bytes and two 64-bit numbers at most 40 more. The rest is slack for a payload that
         * encodes a little longer than it was stored, such as an old event that gains a newer field's default.
         */
        const val ENVELOPE_BYTES = 128L
    }
}

/** The length of this string in UTF-8, without encoding it. */
@Suppress("MagicNumber") // UTF-8's own code point ranges and byte counts.
private fun String.utf8Size(): Long {
    var bytes = 0L
    var i = 0
    while (i < length) {
        val c = this[i]
        bytes +=
            when {
                c.code < 0x80 -> {
                    1
                }

                c.code < 0x800 -> {
                    2
                }

                Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(this[i + 1]) -> {
                    i++
                    4
                }

                else -> {
                    3
                }
            }
        i++
    }
    return bytes
}
