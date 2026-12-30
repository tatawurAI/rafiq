package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.Timeline
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps each session's kept fold in the cache too, so the first open after Android ends the app's process starts from
 * it and folds only the events cached after it, not the whole cache from the start (ADR 0022).
 *
 * A snapshot is written off the screen's thread, [settle] after its fold was kept and at most once per [gap] for one
 * session, never per event. It holds what a kept fold holds, the current conversation and what it needs to resume
 * (ADR 0023), and the cached event at its `seq`. It is used only when that event is still in the cache as it was, so a
 * snapshot from a log your server has since reset, or one ahead of a cache that was dropped, is never taken for the
 * current chat. A snapshot in another [FORMAT], or one that does not decode, is thrown away and the cache folded from
 * the start, as with no snapshot at all.
 *
 * @param work runs the encoding and decoding, one snapshot at a time.
 * @param limits how many snapshots the cache keeps and how many bytes they hold together.
 */
internal class FoldSnapshots(
    private val store: EventStore,
    private val scope: CoroutineScope,
    work: CoroutineDispatcher,
    private val limits: SnapshotLimits = DEFAULT_LIMITS,
    private val settle: Duration = SETTLE,
    private val gap: Duration = GAP,
) {
    private val writer = work.limitedParallelism(1)

    // Guards everything below. Held only for a map lookup or update, never across a suspension.
    private val guard = Any()
    private val pending = HashMap<String, SessionScreenState>()
    private val writing = HashSet<String>()
    private val written = HashMap<String, Long>()
    private val generations = HashMap<String, Long>()
    private var era = 0L

    /** Writes [state] as its session's snapshot after [settle], or a newer state of it kept by then. */
    fun save(state: SessionScreenState) {
        if (state.lastSeq <= 0) return
        val start =
            synchronized(guard) {
                if (written[state.sessionId] == state.lastSeq) {
                    pending.remove(state.sessionId)
                    false
                } else {
                    pending[state.sessionId] = state
                    writing.add(state.sessionId)
                }
            }
        if (start) scope.launch(writer) { writeWhilePending(state.sessionId) }
    }

    /**
     * Forgets what is waiting to be written for [sessionId], and stops a write of it on its way, as when its cache is
     * thrown away. The cache drops the stored snapshot with the session's events.
     */
    fun forget(sessionId: String) {
        synchronized(guard) {
            pending.remove(sessionId)
            written.remove(sessionId)
            generations[sessionId] = (generations[sessionId] ?: 0) + 1
        }
    }

    /** As [forget], for every session, as when the app pairs with another server. */
    fun forgetAll() {
        synchronized(guard) {
            pending.clear()
            written.clear()
            era++
        }
    }

    /**
     * The snapshot of [sessionId], when it is in this [FORMAT], decodes, and its event at its `seq` is still cached as
     * it was, which [cachedTo], the newest cached `seq`, must reach. Null otherwise, and a snapshot that cannot be
     * used is dropped. A cache that fails to read it counts as no snapshot: folding the cache meets the same error.
     */
    suspend fun restore(
        sessionId: String,
        cachedTo: Long,
    ): SessionScreenState? {
        val stored =
            try {
                store.snapshot(sessionId)
            } catch (_: CacheException) {
                null
            }
        val body = stored?.takeIf { it.format == FORMAT && it.lastSeq in 1..cachedTo }?.let(::decodeOrNull)
        val usable =
            body?.takeIf {
                it.state.sessionId == sessionId &&
                    it.state.lastSeq == it.anchor.seq &&
                    it.anchor.seq == stored.lastSeq &&
                    it.anchor == store.eventsPage(sessionId, stored.lastSeq - 1, limit = 1).firstOrNull()
            }
        if (usable == null) {
            if (stored != null) dropQuietly(sessionId)
        } else {
            synchronized(guard) { written[sessionId] = usable.anchor.seq }
        }
        return usable?.state?.withTimelines()
    }

    private suspend fun writeWhilePending(sessionId: String) {
        try {
            delay(settle)
            while (true) {
                val next =
                    synchronized(guard) {
                        val state = pending.remove(sessionId)
                        if (state == null) writing.remove(sessionId)
                        state?.let { it to stampOf(sessionId) }
                    } ?: return
                write(next.first, next.second)
                delay(gap)
            }
        } finally {
            // Also when the app's scope ends, so a later save can start again.
            synchronized(guard) { writing.remove(sessionId) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // A snapshot is a shortcut: a failure to write one must never stop the app.
    private suspend fun write(
        state: SessionScreenState,
        stamp: Pair<Long, Long>,
    ) {
        try {
            // The event the fold reached must be cached already: a snapshot never runs ahead of the events it covers.
            val anchor =
                store.eventsPage(state.sessionId, state.lastSeq - 1, limit = 1).firstOrNull()?.takeIf {
                    it.seq == state.lastSeq
                } ?: return
            val bytes = encode(SnapshotBody(anchor, state))
            // A cache thrown away since the fold was kept may already hold another log's events.
            if (synchronized(guard) { stampOf(state.sessionId) != stamp }) return
            store.putSnapshot(StoredSnapshot(state.sessionId, state.lastSeq, FORMAT, bytes), limits)
            synchronized(guard) { if (stampOf(state.sessionId) == stamp) written[state.sessionId] = state.lastSeq }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Unit
        }
    }

    @Suppress("SwallowedException") // A snapshot the cache cannot drop now is replaced by the next write.
    private suspend fun dropQuietly(sessionId: String) {
        try {
            store.forgetSnapshot(sessionId)
        } catch (_: CacheException) {
            Unit
        }
    }

    private fun stampOf(sessionId: String): Pair<Long, Long> = era to (generations[sessionId] ?: 0)

    internal companion object {
        /**
         * The snapshot's format: a version, and a fingerprint of the shape of everything it holds ([shapeOf]), so a
         * field added, renamed or removed in any persisted class gives another format. Raise the version whenever the
         * fold changes in a way its shape does not show, such as a reducer that folds the same events differently.
         * The cache also throws away a snapshot written by another build of the app.
         */
        val FORMAT = "fold-1/" + crc(shapeOf(SnapshotBody.serializer().descriptor))

        // Eight sessions, as many as SessionFolds keeps in memory. Compressed, a fold takes far less than its estimate:
        // the 50,000-event session of the benchmark (FoldSnapshotBench) comes to 1.3 MiB at most.
        val DEFAULT_LIMITS = SnapshotLimits(sessions = 8, bytes = 32L * 1024 * 1024)

        // A load's end and the view closing a moment later make one write, not two.
        val SETTLE = 3.seconds

        // A session the background tops up every poll is written at most this often.
        val GAP = 30.seconds

        @OptIn(ExperimentalSerializationApi::class)
        fun encode(body: SnapshotBody): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { snapshotJson.encodeToStream(SnapshotBody.serializer(), body, it) }
            return out.toByteArray()
        }

        @OptIn(ExperimentalSerializationApi::class)
        @Suppress("TooGenericExceptionCaught") // Bytes from disk: anything they throw while decoding is a miss.
        fun decodeOrNull(stored: StoredSnapshot): SnapshotBody? =
            try {
                GZIPInputStream(stored.bytes.inputStream()).use {
                    snapshotJson.decodeFromStream(SnapshotBody.serializer(), it)
                }
            } catch (_: Exception) {
                null
            }

        // The protocol's own settings, so the protocol types inside a fold encode as they do on the wire, except that
        // a key this build does not write makes the snapshot a miss instead of being skipped.
        private val snapshotJson = Json(from = protocolJson) { ignoreUnknownKeys = false }

        /**
         * The shape of what [descriptor] encodes: every class's serial name, its fields' names and whether each is
         * optional, and enum entries, all the way down. A class met again is named, not walked again.
         */
        @OptIn(ExperimentalSerializationApi::class)
        fun shapeOf(
            descriptor: SerialDescriptor,
            seen: MutableSet<String> = mutableSetOf(),
        ): String {
            if (!seen.add(descriptor.serialName)) return descriptor.serialName
            val elements =
                (0 until descriptor.elementsCount).joinToString(",") { i ->
                    val optional = if (descriptor.isElementOptional(i)) "?" else ""
                    descriptor.getElementName(i) + optional + ":" + shapeOf(descriptor.getElementDescriptor(i), seen)
                }
            return "${descriptor.serialName}<${descriptor.kind}>($elements)"
        }

        private fun crc(text: String): String = CRC32().apply { update(text.toByteArray()) }.value.toString(HEX)

        private const val HEX = 16
    }
}

/** What a snapshot holds: the fold, and the event at its `seq` that the cache must still hold for it to be used. */
@Serializable
internal class SnapshotBody(
    @SerialName("anchor") val anchor: Event,
    @SerialName("state") val state: SessionScreenState,
)

/** [this] with its timelines indexed again, as the reducer keeps them, so the next event does not copy one. */
private fun SessionScreenState.withTimelines(): SessionScreenState =
    copy(timelines = timelines.mapValues { (_, items) -> Timeline.of(items) }.toPersistentMap())
