package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.client.sync.SnapshotLimits
import ai.tatawur.rafiq.client.sync.StoredSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * How the app's cache keeps fold snapshots (ADR 0022): in parts small enough for Android to read, read back whole,
 * only by the build that wrote them, and dropped with the session's events.
 */
class RoomSnapshotTest {
    private val dao = MemoryCacheDao()
    private val store = RoomEventStore(dao, build = "7-1765584000000")
    private val big = Random(7).nextBytes(SNAPSHOT_PART_BYTES * 2 + 100)

    init {
        // The events the snapshots below reach: a snapshot is kept only while its event is cached.
        for ((sessionId, seq) in listOf(
            "ses_weather" to 42L,
            "ses_weather" to 1L,
            "ses_weather" to 2L,
            "ses_docs" to 9L,
        )) {
            dao.events += EventRow(sessionId, seq, seq, "{}")
        }
        for (sessionId in listOf("ses_a", "ses_b", "ses_c")) dao.events += EventRow(sessionId, 1, 1, "{}")
    }

    @Test
    fun a_snapshot_whose_event_is_no_longer_cached_is_not_kept() =
        runTest {
            store.forgetSession("ses_weather")

            store.putSnapshot(StoredSnapshot("ses_weather", 42, "fold-1", big), LIMITS)

            assertNull(store.snapshot("ses_weather"))
        }

    @Test
    fun a_snapshot_bigger_than_one_row_reads_back_whole() =
        runTest {
            store.putSnapshot(StoredSnapshot("ses_weather", 42, "fold-1", big), LIMITS)

            val read = store.snapshot("ses_weather")

            assertEquals(3, dao.parts.size, "parts small enough to read")
            assertEquals("fold-1", read?.format)
            assertEquals(42L, read?.lastSeq)
            assertContentEquals(big, read?.bytes)
        }

    @Test
    fun a_snapshot_written_by_another_build_is_not_read_as_this_builds() =
        runTest {
            store.putSnapshot(StoredSnapshot("ses_weather", 42, "fold-1", big), LIMITS)

            val updated = RoomEventStore(dao, build = "7-1765590000000")

            assertNotEquals("fold-1", updated.snapshot("ses_weather")?.format)
        }

    @Test
    fun a_snapshot_with_a_part_missing_is_not_read_as_whole() =
        runTest {
            store.putSnapshot(StoredSnapshot("ses_weather", 42, "fold-1", big), LIMITS)
            dao.parts.removeAt(1)

            assertNotEquals("fold-1", store.snapshot("ses_weather")?.format)
        }

    @Test
    fun forgetting_a_session_or_the_whole_cache_drops_its_snapshot() =
        runTest {
            store.putSnapshot(StoredSnapshot("ses_weather", 42, "fold-1", big), LIMITS)
            store.putSnapshot(StoredSnapshot("ses_docs", 9, "fold-1", byteArrayOf(1)), LIMITS)

            store.forgetSession("ses_weather")

            assertNull(store.snapshot("ses_weather"))
            assertEquals(9L, store.snapshot("ses_docs")?.lastSeq)
            store.clear()
            assertNull(store.snapshot("ses_docs"))
        }

    @Test
    fun the_snapshot_written_longest_ago_goes_first() =
        runTest {
            val limits = SnapshotLimits(sessions = 2, bytes = Long.MAX_VALUE)
            for (id in listOf("ses_a", "ses_b", "ses_a", "ses_c")) {
                store.putSnapshot(StoredSnapshot(id, 1, "fold-1", byteArrayOf(1)), limits)
            }

            assertNull(store.snapshot("ses_b"))
            assertEquals(1L, store.snapshot("ses_a")?.lastSeq)
            assertEquals(1L, store.snapshot("ses_c")?.lastSeq)
        }

    @Test
    fun a_snapshot_bigger_than_the_limit_is_not_kept_and_its_old_one_goes() =
        runTest {
            store.putSnapshot(StoredSnapshot("ses_weather", 1, "fold-1", byteArrayOf(1)), LIMITS)

            store.putSnapshot(StoredSnapshot("ses_weather", 2, "fold-1", big), SnapshotLimits(8, bytes = 1_000))

            assertNull(store.snapshot("ses_weather"))
        }

    private companion object {
        val LIMITS = SnapshotLimits(sessions = 8, bytes = Long.MAX_VALUE)
    }
}

/** [CacheDao] in memory, for the store's own logic. The transactions run as written, one call after another. */
private class MemoryCacheDao : CacheDao() {
    val events = mutableListOf<EventRow>()
    val parts = mutableListOf<SnapshotPartRow>()
    private val summaries = mutableListOf<SummaryRow>()

    override suspend fun eventsAfter(
        sessionId: String,
        afterSeq: Long,
    ) = events.filter { it.sessionId == sessionId && it.seq > afterSeq }.sortedBy { it.seq }

    override suspend fun eventsPage(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ) = eventsAfter(sessionId, afterSeq).take(limit)

    override suspend fun lastSeq(sessionId: String) = events.filter { it.sessionId == sessionId }.maxOfOrNull { it.seq }

    override suspend fun deleteEvents(sessionId: String) {
        events.removeAll { it.sessionId == sessionId }
    }

    override suspend fun hasEvent(
        sessionId: String,
        seq: Long,
    ) = events.any { it.sessionId == sessionId && it.seq == seq }

    override suspend fun snapshotParts(sessionId: String) =
        parts.filter { it.sessionId == sessionId }.sortedBy { it.part }

    override suspend fun lastWritten() = parts.maxOfOrNull { it.written } ?: 0

    override suspend fun snapshotSizes() =
        parts
            .groupBy { it.sessionId }
            .map { (id, rows) -> rows.maxOf { it.written } to SnapshotSize(id, rows.sumOf { it.data.size.toLong() }) }
            .sortedByDescending { it.first }
            .map { it.second }

    override suspend fun putSnapshotParts(rows: List<SnapshotPartRow>) {
        parts += rows
    }

    override suspend fun deleteSnapshot(sessionId: String) {
        parts.removeAll { it.sessionId == sessionId }
    }

    override suspend fun deleteSnapshots(sessionIds: List<String>) {
        parts.removeAll { it.sessionId in sessionIds }
    }

    override suspend fun deleteAllSnapshots() = parts.clear()

    override suspend fun putEvent(row: EventRow) {
        events += row
    }

    override suspend fun putEvents(rows: List<EventRow>) {
        events += rows
    }

    override suspend fun summaries() = summaries.toList()

    override suspend fun putSummaries(rows: List<SummaryRow>) {
        summaries += rows
    }

    override suspend fun deleteSummaries() = summaries.clear()

    override suspend fun deleteEvents() = events.clear()
}
