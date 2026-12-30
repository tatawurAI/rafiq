package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.api.SessionSummary
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * The event cache failed: a full disk, a locked or damaged database, or a read the store could not finish. The sync
 * code catches this type alone, so a cache error is told apart from a bug in the code around it, which still fails
 * loudly.
 */
internal class CacheException(
    cause: Throwable,
) : IOException(cause)

/**
 * [store] with every failure but cancellation turned into a [CacheException]. The store's own errors are
 * platform types, such as Android's SQLite exceptions, that this plain Kotlin module cannot name.
 */
@Suppress("TooManyFunctions") // One function per method of the port it guards.
internal class GuardedEventStore(
    private val store: EventStore,
) : EventStore {
    override suspend fun events(sessionId: String): List<Event> = guarded { store.events(sessionId) }

    override suspend fun eventsAfter(
        sessionId: String,
        afterSeq: Long,
    ): List<Event> = guarded { store.eventsAfter(sessionId, afterSeq) }

    override suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<Event> = guarded { store.eventsPage(sessionId, afterSeq, limit) }

    override suspend fun lastSeq(sessionId: String): Long = guarded { store.lastSeq(sessionId) }

    override suspend fun forgetSession(sessionId: String) = guarded { store.forgetSession(sessionId) }

    override suspend fun append(event: Event) = guarded { store.append(event) }

    override suspend fun appendAll(events: List<Event>) = guarded { store.appendAll(events) }

    override suspend fun summaries(): List<SessionSummary> = guarded { store.summaries() }

    override suspend fun replaceSummaries(summaries: List<SessionSummary>) =
        guarded { store.replaceSummaries(summaries) }

    override suspend fun clear() = guarded { store.clear() }

    @Suppress("TooGenericExceptionCaught") // The point: whatever the platform's store throws becomes one known type.
    private inline fun <T> guarded(block: () -> T): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: CacheException) {
            throw failed
        } catch (failed: Exception) {
            throw CacheException(failed)
        }
}

/**
 * A failure the sync code recovered from, for the app's log. It names the session and the `seq`, never what an event
 * holds.
 *
 * @property sessionId the session whose load or stream failed.
 * @property seq the event that could not be applied, or null when the failure was not tied to one event.
 * @property error the class name of what was thrown, without its message, which may quote cached content.
 */
data class SyncFailure(
    val kind: Kind,
    val sessionId: String,
    val seq: Long?,
    val error: String,
) {
    /** Where the failure happened. */
    enum class Kind {
        /** The cache failed while a session opened. Its cached history was dropped and loads again. */
        CACHE,

        /** An event failed to apply on the socket again and again, so the session stopped streaming. */
        APPLY,

        /** A background load failed. It is tried again later. */
        BACKGROUND,
    }

    internal companion object {
        fun of(
            kind: Kind,
            sessionId: String,
            seq: Long?,
            thrown: Throwable,
        ): SyncFailure {
            // The store's own error says more than the wrapper around it.
            val cause = if (thrown is CacheException) thrown.cause ?: thrown else thrown
            return SyncFailure(kind, sessionId, seq, cause.javaClass.name)
        }
    }
}
