package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.client.sync.SnapshotLimits
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The app's offline cache. It holds only what the bridge already has, so a schema change with no migration drops it
 * and the app replays from the bridge. A change that only adds a table migrates, so an update of the app keeps the
 * cached histories. Room writes each version's schema to `android/schemas`, and `CacheMigrationTest` checks each
 * migration against them.
 */
@Database(entities = [EventRow::class, SummaryRow::class, SnapshotPartRow::class], version = 2, exportSchema = true)
abstract class CacheDatabase : RoomDatabase() {
    abstract fun cache(): CacheDao

    companion object {
        /** The statements that take a version 1 cache to version 2: the fold snapshots' table (ADR 0022). */
        val MIGRATION_1_2_SQL =
            listOf(
                "CREATE TABLE IF NOT EXISTS `fold_snapshots` (`session_id` TEXT NOT NULL, `part` INTEGER NOT NULL, " +
                    "`last_seq` INTEGER NOT NULL, `format` TEXT NOT NULL, `written` INTEGER NOT NULL, " +
                    "`data` BLOB NOT NULL, PRIMARY KEY(`session_id`, `part`))",
            )

        /** Adds the fold snapshots' table and keeps every cached event and summary. */
        val MIGRATION_1_2: Migration =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) = MIGRATION_1_2_SQL.forEach(db::execSQL)
            }
    }
}

/**
 * One cached event. The payload stays the JSON the bridge sent, so a kind this build does not know
 * survives until a newer build can read it.
 */
@Entity(tableName = "events", primaryKeys = ["session_id", "seq"])
data class EventRow(
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "seq") val seq: Long,
    @ColumnInfo(name = "ts_ms") val timestampMs: Long,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
)

/** One row of the session list as last fetched, as the `SessionSummary` JSON. */
@Entity(tableName = "summaries")
data class SummaryRow(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "summary_json") val summaryJson: String,
)

/**
 * One part of a session's fold snapshot (ADR 0022). A snapshot can be larger than Android reads from one row at a time,
 * so it is stored in parts of at most [SNAPSHOT_PART_BYTES], written and dropped together.
 *
 * @property lastSeq the newest event `seq` the fold covers.
 * @property format what the bytes hold, with the build of the app that wrote them.
 * @property written the order snapshots were written in, so the oldest go first.
 */
@Entity(tableName = "fold_snapshots", primaryKeys = ["session_id", "part"])
class SnapshotPartRow(
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "part") val part: Int,
    @ColumnInfo(name = "last_seq") val lastSeq: Long,
    @ColumnInfo(name = "format") val format: String,
    @ColumnInfo(name = "written") val written: Long,
    @ColumnInfo(name = "data") val data: ByteArray,
)

/** How many bytes a session's fold snapshot holds in the cache. */
data class SnapshotSize(
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "bytes") val bytes: Long,
)

// Android reads a query's rows through a window of about 2 MB, and a row bigger than that cannot be read at all.
const val SNAPSHOT_PART_BYTES = 512 * 1024

/** Reads and writes [CacheDatabase]. */
@Dao
@Suppress("TooManyFunctions") // One function per query: splitting the DAO would split one cache's transactions.
abstract class CacheDao {
    @Query("SELECT * FROM events WHERE session_id = :sessionId AND seq > :afterSeq ORDER BY seq")
    abstract suspend fun eventsAfter(
        sessionId: String,
        afterSeq: Long,
    ): List<EventRow>

    @Query("SELECT * FROM events WHERE session_id = :sessionId AND seq > :afterSeq ORDER BY seq LIMIT :limit")
    abstract suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<EventRow>

    @Query("SELECT MAX(seq) FROM events WHERE session_id = :sessionId")
    abstract suspend fun lastSeq(sessionId: String): Long?

    @Query("DELETE FROM events WHERE session_id = :sessionId")
    abstract suspend fun deleteEvents(sessionId: String)

    /** Forgets the cached events of [sessionId] and its fold snapshot, together. */
    @Transaction
    open suspend fun forgetSession(sessionId: String) {
        deleteEvents(sessionId)
        deleteSnapshot(sessionId)
    }

    @Query("SELECT * FROM fold_snapshots WHERE session_id = :sessionId ORDER BY part")
    abstract suspend fun snapshotParts(sessionId: String): List<SnapshotPartRow>

    /**
     * Keeps [parts] as the fold snapshot of [sessionId] in place of its old one, then drops the snapshots written
     * longest ago until the rest fit [limits]. A snapshot bigger than [limits] on its own is not kept, and neither is
     * one whose event at [lastSeq] is not cached: checked in the same transaction, so a snapshot never outlives the
     * events it covers, also when the session's events or the whole cache were dropped while it was encoded.
     */
    @Transaction
    open suspend fun replaceSnapshot(
        sessionId: String,
        lastSeq: Long,
        format: String,
        parts: List<ByteArray>,
        limits: SnapshotLimits,
    ) {
        deleteSnapshot(sessionId)
        if (parts.sumOf { it.size.toLong() } > limits.bytes || !hasEvent(sessionId, lastSeq)) return
        val written = lastWritten() + 1
        putSnapshotParts(parts.mapIndexed { i, data -> SnapshotPartRow(sessionId, i, lastSeq, format, written, data) })
        val over = limits.over(snapshotSizes().map { it.sessionId to it.bytes })
        if (over.isNotEmpty()) deleteSnapshots(over)
    }

    @Query("SELECT EXISTS(SELECT 1 FROM events WHERE session_id = :sessionId AND seq = :seq)")
    abstract suspend fun hasEvent(
        sessionId: String,
        seq: Long,
    ): Boolean

    @Query("SELECT COALESCE(MAX(written), 0) FROM fold_snapshots")
    abstract suspend fun lastWritten(): Long

    @Query(
        "SELECT session_id, SUM(LENGTH(data)) AS bytes FROM fold_snapshots GROUP BY session_id " +
            "ORDER BY MAX(written) DESC",
    )
    abstract suspend fun snapshotSizes(): List<SnapshotSize>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putSnapshotParts(rows: List<SnapshotPartRow>)

    @Query("DELETE FROM fold_snapshots WHERE session_id = :sessionId")
    abstract suspend fun deleteSnapshot(sessionId: String)

    @Query("DELETE FROM fold_snapshots WHERE session_id IN (:sessionIds)")
    abstract suspend fun deleteSnapshots(sessionIds: List<String>)

    @Query("DELETE FROM fold_snapshots")
    abstract suspend fun deleteAllSnapshots()

    // Replays resend events, so the same (session, seq) replaces the stored row.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putEvent(row: EventRow)

    // One transaction for a session's whole history, which can be thousands of rows.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putEvents(rows: List<EventRow>)

    @Query("SELECT * FROM summaries")
    abstract suspend fun summaries(): List<SummaryRow>

    /** Replaces the whole session list, so sessions the bridge no longer has disappear. */
    @Transaction
    open suspend fun replaceSummaries(rows: List<SummaryRow>) {
        deleteSummaries()
        putSummaries(rows)
    }

    /** Forgets every event, summary and fold snapshot. */
    @Transaction
    open suspend fun clear() {
        deleteEvents()
        deleteSummaries()
        deleteAllSnapshots()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putSummaries(rows: List<SummaryRow>)

    @Query("DELETE FROM summaries")
    abstract suspend fun deleteSummaries()

    @Query("DELETE FROM events")
    abstract suspend fun deleteEvents()
}
