package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

/** One event as the bridge sends it on a socket. */
fun Event.line(): String = protocolJson.encodeToString(Event.serializer(), this)

/**
 * A bridge's `GET /sessions/{id}/events`, answering [pageSize] events at a time from [log]. Without the route it
 * answers 404 as an older bridge does.
 *
 * A test can make the call fail at once with [failWith], or hold it until the test lets go: set [gate] and the
 * call waits on it, then answers (or fails, if the test completes the gate with an exception). Each call is counted
 * in [requestedAfter] before it waits.
 */
class BacklogBridge(
    private val log: List<Event>,
    private val sessionId: String,
    private val pageSize: Int = Int.MAX_VALUE,
    private val routeExists: Boolean = true,
) : HttpTransport {
    val requestedAfter = mutableListOf<Long>()

    /** When set, every call throws this, as a refused connection does. */
    var failWith: Throwable? = null

    /** When set, every call waits for it before it answers. */
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun execute(request: HttpRequest): HttpResponse {
        check("/sessions/$sessionId/events?after=" in request.url) { "Unexpected call: ${request.url}" }
        val after = request.url.substringAfter("after=").toLong()
        requestedAfter += after
        failWith?.let { throw it }
        gate?.await()
        if (!routeExists) return HttpResponse(NOT_FOUND, """{"error":{"code":"not_found","message":"No route."}}""")
        val rest = log.filter { it.seq > after }
        val page = rest.take(pageSize)
        val backlog = SessionBacklog(page, page.lastOrNull()?.seq ?: after, more = rest.size > page.size)
        return HttpResponse(OK, protocolJson.encodeToString(SessionBacklog.serializer(), backlog))
    }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404
    }
}

/** A bridge's socket that replays everything after `after`, [frameGapMs] apart, then stays open. */
class ReplayingSource(
    private val log: List<Event>,
    private val frameGapMs: Long = 0,
) : EventSource {
    val requestedAfter = mutableListOf<Long>()

    override fun open(
        url: String,
        token: String,
    ) = flow {
        val after = url.substringAfter("after=").toLong()
        requestedAfter += after
        emit(SocketFrame.Opened)
        log.filter { it.seq > after }.forEach {
            delay(frameGapMs)
            emit(SocketFrame.Text(it.line()))
        }
        awaitCancellation()
    }
}

/** A bridge's socket that opens and then has nothing to say. */
class IdleSource : EventSource {
    override fun open(
        url: String,
        token: String,
    ) = flow {
        emit(SocketFrame.Opened)
        awaitCancellation()
    }
}
