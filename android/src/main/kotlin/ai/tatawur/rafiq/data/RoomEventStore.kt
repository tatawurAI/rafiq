package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.client.sync.EventStore
import ai.tatawur.rafiq.client.sync.SnapshotLimits
import ai.tatawur.rafiq.client.sync.StoredSnapshot
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import android.content.Context
import androidx.room.Room

/**
 * The [EventStore] the app uses, over [CacheDatabase]. Rows that no longer parse are skipped.
 *
 * @param build names the installed build of the app ([installedBuild]). A fold snapshot written by any other build is
 *   handed back under a format no build writes, so it is thrown away unread: a new build may fold differently.
 */
@Suppress("TooManyFunctions") // One function per EventStore port, and two small codecs beside them.
class RoomEventStore(
    private val dao: CacheDao,
    private val build: String,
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

    override suspend fun forgetSession(sessionId: String) = dao.forgetSession(sessionId)

    override suspend fun snapshot(sessionId: String): StoredSnapshot? {
        val parts = dao.snapshotParts(sessionId)
        val first = parts.firstOrNull() ?: return null
        // The parts are written in one transaction, so parts that do not match each other are a damaged snapshot.
        val whole =
            parts.withIndex().all { (i, part) ->
                part.part == i && part.lastSeq == first.lastSeq && part.format == first.format &&
                    part.written == first.written
            }
        val bytes = ByteArray(parts.sumOf { it.data.size })
        var at = 0
        for (part in parts) {
            part.data.copyInto(bytes, at)
            at += part.data.size
        }
        val format = first.format.removeSuffix(buildSuffix).takeIf { whole && it != first.format } ?: OTHER_FORMAT
        return StoredSnapshot(sessionId, first.lastSeq, format, bytes)
    }

    override suspend fun putSnapshot(
        snapshot: StoredSnapshot,
        limits: SnapshotLimits,
    ) {
        val parts =
            (snapshot.bytes.indices step SNAPSHOT_PART_BYTES).map { from ->
                snapshot.bytes.copyOfRange(from, minOf(from + SNAPSHOT_PART_BYTES, snapshot.bytes.size))
            }
        dao.replaceSnapshot(snapshot.sessionId, snapshot.lastSeq, snapshot.format + buildSuffix, parts, limits)
    }

    override suspend fun forgetSnapshot(sessionId: String) = dao.deleteSnapshot(sessionId)

    private val buildSuffix get() = "@$build"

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

    companion object {
        // What a snapshot from another build, or a damaged one, reads as. No build writes it.
        private const val OTHER_FORMAT = "other"

        /** The app's cache, in the database file it has always had. */
        fun open(context: Context): RoomEventStore =
            RoomEventStore(
                Room
                    .databaseBuilder(context, CacheDatabase::class.java, "rafiq-cache.db")
                    .addMigrations(CacheDatabase.MIGRATION_1_2)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .cache(),
                installedBuild(context),
            )

        /**
         * Names the installed build of the app. Installing or updating the app, even with the same version, gives a
         * new name, since a build in development keeps its version.
         */
        fun installedBuild(context: Context): String =
            context.packageManager.getPackageInfo(context.packageName, 0).let {
                "${it.longVersionCode}-${it.lastUpdateTime}"
            }
    }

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
