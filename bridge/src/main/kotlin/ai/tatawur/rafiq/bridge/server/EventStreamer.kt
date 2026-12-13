package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.store.SlowConsumerException
import ai.tatawur.rafiq.protocol.Event

/**
 * Feeds one client a session's events: first the stored events after a given `seq`, then live ones,
 * with no gap and no repeat where the two meet.
 *
 * The order that makes it work: read the log until it has nothing newer, then subscribe, so nothing appended
 * from then on can be missed, then read the log again from where the first pass ended, then drain what was
 * buffered meanwhile, skipping what the replays already sent. The long first pass holds no buffer, so a busy
 * session cannot overflow it while a slow phone catches up.
 *
 * @param bufferSize how many live events may wait while the client is slow, the short second pass included.
 *   Past that the stream fails with [SlowConsumerException] and the client reconnects and replays.
 */
class EventStreamer(
    private val log: EventLog,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    /**
     * Calls [send] for every event of [sessionId] with `seq` greater than [afterSeq], in order, and keeps
     * going as events arrive. Runs until cancelled.
     *
     * @throws SlowConsumerException when [send] is too slow for the live events to wait.
     */
    suspend fun stream(
        sessionId: String,
        afterSeq: Long,
        send: suspend (Event) -> Unit,
    ) {
        // The long replay runs before the subscription, so events a busy session adds while a slow phone catches
        // up wait in the log, not in the live buffer, and cannot overflow it. Only the short second pass, from
        // where the first ended, overlaps the subscription.
        var last = replay(sessionId, afterSeq, send)
        val subscription = log.subscribe(sessionId, bufferSize)
        try {
            last = replay(sessionId, last, send)
            for (event in subscription.events) {
                if (event.seq <= last) continue
                send(event)
                last = event.seq
            }
        } finally {
            subscription.close()
        }
    }

    /** Sends every stored event after [afterSeq], page by page, and returns the last seq sent. */
    private suspend fun replay(
        sessionId: String,
        afterSeq: Long,
        send: suspend (Event) -> Unit,
    ): Long {
        var last = afterSeq
        while (true) {
            val page = log.after(sessionId, last, pageSize)
            if (page.isEmpty()) return last
            for (event in page) {
                send(event)
                last = event.seq
            }
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 1024
        const val DEFAULT_PAGE_SIZE = 500
    }
}
