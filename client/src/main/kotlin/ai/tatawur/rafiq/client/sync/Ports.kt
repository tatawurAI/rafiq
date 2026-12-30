package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

// The platform services the sync logic needs. :android implements them with Room, OkHttp and the
// Android lifecycle, and the tests implement them in memory (ADR 0011).

/**
 * Where the paired bridge is and the device token it accepts.
 *
 * @property baseUrl `https://` with no trailing slash, as [PairingProbe.normaliseUrl] returns it.
 */
data class BridgeCredentials(
    val baseUrl: String,
    val token: String,
) {
    // Holds a secret, so it must never print one.
    override fun toString(): String = "BridgeCredentials(baseUrl=$baseUrl)"
}

/** The app's offline copy of what the bridge sent. Every flow in the app starts from it. */
@Suppress("TooManyFunctions") // One cache: its events, fold snapshots and session list share one store and its drops.
interface EventStore {
    /**
     * Every cached event of [sessionId], in `seq` order. A long history does not fit in memory at once, so the app
     * reads one with [eventsPage] (ADR 0023).
     */
    suspend fun events(sessionId: String): List<Event>

    /** The cached events of [sessionId] after [afterSeq], in `seq` order. Unbounded, like [events]. */
    suspend fun eventsAfter(
        sessionId: String,
        afterSeq: Long,
    ): List<Event> = events(sessionId).filter { it.seq > afterSeq }

    /**
     * At most [limit] cached events of [sessionId] after [afterSeq], in `seq` order. Folding a history page by page
     * holds one page in memory, not the whole history. A page shorter than [limit] can still have more after it, when
     * the store skipped a row it could not read.
     */
    suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<Event> = eventsAfter(sessionId, afterSeq).take(limit)

    /** The highest cached `seq` of [sessionId], or 0 when none is cached. */
    suspend fun lastSeq(sessionId: String): Long = events(sessionId).lastOrNull()?.seq ?: 0

    /**
     * Forgets every cached event of [sessionId], as when your server's log for it no longer matches the cache, and its
     * fold snapshot with them.
     */
    suspend fun forgetSession(sessionId: String)

    /**
     * The fold snapshot of [sessionId] as [putSnapshot] kept it, or null for none (ADR 0022). A store that keeps none
     * returns null, and every first open after a restart folds the cache from the start.
     */
    suspend fun snapshot(sessionId: String): StoredSnapshot? = null

    /**
     * Keeps [snapshot] in place of its session's, in one write, then drops the snapshots written longest ago until
     * the rest fit [limits]. A snapshot bigger than [limits] on its own is not kept, and its session's old one goes.
     * Neither is one whose event at its `seq` is not cached when it is written: a snapshot never outlives its events.
     */
    suspend fun putSnapshot(
        snapshot: StoredSnapshot,
        limits: SnapshotLimits,
    ) = Unit

    /** Drops the fold snapshot of [sessionId] alone, as when it can no longer be read. */
    suspend fun forgetSnapshot(sessionId: String) = Unit

    /** Caches [event]. Storing the same `(session, seq)` again replaces it, so a replay is harmless. */
    suspend fun append(event: Event)

    /** Caches [events] as [append] would, in one write where the store can. */
    suspend fun appendAll(events: List<Event>) = events.forEach { append(it) }

    /** The session list as last fetched. */
    suspend fun summaries(): List<SessionSummary>

    /** Replaces the cached session list with [summaries]. */
    suspend fun replaceSummaries(summaries: List<SessionSummary>)

    /** Forgets everything, fold snapshots included, for unpairing. */
    suspend fun clear()
}

/**
 * A session's fold as the cache keeps it across a restart of the app (ADR 0022). The store does not read [bytes]:
 * [FoldSnapshots] writes and checks them.
 *
 * @property lastSeq the newest event `seq` the fold covers.
 * @property format what [bytes] hold, as [FoldSnapshots] names it. Any other format is thrown away unread.
 */
class StoredSnapshot(
    val sessionId: String,
    val lastSeq: Long,
    val format: String,
    val bytes: ByteArray,
) {
    override fun toString(): String = "StoredSnapshot($sessionId, lastSeq=$lastSeq, $format, ${bytes.size} bytes)"
}

/**
 * How many fold snapshots the cache keeps, and how many bytes they may hold together. The ones written longest ago go
 * first.
 */
data class SnapshotLimits(
    val sessions: Int,
    val bytes: Long,
) {
    /**
     * The sessions to drop from [sizes], each session with its snapshot's size in bytes, the most recently written
     * first, so the rest fit these limits.
     */
    fun over(sizes: List<Pair<String, Long>>): List<String> {
        var total = 0L
        val kept =
            sizes.take(sessions).takeWhile { (_, size) ->
                total += size
                total <= bytes
            }
        return sizes.drop(kept.size).map { it.first }
    }
}

/** The HTTP verbs the bridge's routes use. */
enum class HttpMethod { GET, POST, PUT, DELETE }

/**
 * One call to the bridge.
 *
 * @property token sent as `Authorization: Bearer`, or null for the open `GET /health`.
 * @property jsonBody the request body as JSON, or null for none.
 * @property fileBody a body of raw bytes, sent in place of [jsonBody], or null for none.
 */
data class HttpRequest(
    val method: HttpMethod,
    val url: String,
    val token: String?,
    val jsonBody: String? = null,
    val fileBody: FileBody? = null,
) {
    // Holds a secret, so it must never print one.
    override fun toString(): String = "HttpRequest($method $url)"
}

/**
 * Raw bytes to send as a request body, such as an image. Uploads can take longer than a JSON call, so a transport
 * may give them a longer time limit.
 *
 * @property contentType the media type of [bytes], for example `image/jpeg`.
 */
class FileBody(
    val bytes: ByteArray,
    val contentType: String,
) {
    override fun toString(): String = "FileBody($contentType, ${bytes.size} bytes)"
}

/**
 * Whatever the bridge answered, success or not.
 *
 * @property retryAfterSeconds the `Retry-After` header as a number of seconds, or null when absent or a date.
 */
data class HttpResponse(
    val status: Int,
    val body: String,
    val retryAfterSeconds: Long? = null,
)

/** Sends HTTP requests. */
fun interface HttpTransport {
    /**
     * Sends [request] and returns the answer, whatever its status.
     *
     * @throws IOException when nothing answered: no network, DNS, TLS or a timeout.
     */
    suspend fun execute(request: HttpRequest): HttpResponse
}

/** What a socket from [EventSource] delivers. */
sealed interface SocketFrame {
    /** The handshake succeeded and the bridge is streaming. */
    data object Opened : SocketFrame

    /** One text frame, which the bridge fills with one event as JSON. */
    data class Text(
        val text: String,
    ) : SocketFrame
}

/** Opens `WS /events` sockets. */
fun interface EventSource {
    /**
     * A cold flow that opens a socket to [url] with the token as a `Sec-WebSocket-Protocol` value when
     * collected, and closes it when collection stops. It completes when the bridge closes the socket.
     *
     * @throws HandshakeRejectedException when the bridge answers the handshake with an HTTP error.
     * @throws IOException when the connection fails or drops.
     */
    fun open(
        url: String,
        token: String,
    ): Flow<SocketFrame>
}

/**
 * The bridge refused a socket handshake with HTTP [status], for example 401 for a wrong token. [code] is the
 * error code from the answer's body, such as [ai.tatawur.rafiq.protocol.api.AuthErrorCodes.IDENTITY_MISMATCH], or null.
 */
class HandshakeRejectedException(
    val status: Int,
    val code: String? = null,
) : IOException("The bridge refused the socket with HTTP $status.")

/** The error code in a bridge error body, or null when the body is not one. For a refused socket handshake. */
fun apiErrorCode(body: String): String? =
    try {
        protocolJson.decodeFromString(ApiError.serializer(), body).error.code
    } catch (_: IllegalArgumentException) {
        null
    }

/** What the app's process is doing, which decides whether it may hold a socket open. */
interface AppConditions {
    /** True while any of the app's screens is visible. */
    val foreground: StateFlow<Boolean>

    /** True while the phone has a network. A change from false to true cuts any backoff short. */
    val networkAvailable: StateFlow<Boolean>
}
