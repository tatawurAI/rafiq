package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.LongSession
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The fold snapshot in the cache (ADR 0022): a fold restored from it and the events cached after it equal a full fold,
 * and a snapshot that cannot be trusted is never used.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceUntilIdle lets the snapshot writer run.
class FoldSnapshotsTest {
    @Test
    fun a_snapshot_with_the_events_after_it_equals_a_full_fold_wherever_it_was_cut() =
        runTest {
            for ((name, log) in logs()) {
                val sessionId = log.first().sessionId
                val full = SessionReducer.fold(sessionId, log)
                for (cut in cuts(log.size)) {
                    val store = InMemoryEventStore().apply { appendAll(log) }
                    snapshots(store).save(SessionReducer.fold(sessionId, log.take(cut)))
                    advanceUntilIdle()

                    val restored = snapshots(store).restore(sessionId, store.lastSeq(sessionId))

                    assertNotNull(restored, "$name cut at $cut")
                    val folded = store.foldCached(restored)
                    assertEquals(full, folded, "$name cut at $cut")
                    for (threadId in full.earlier.keys) {
                        assertEquals(
                            store.earlierHistory(full, threadId),
                            store.earlierHistory(folded, threadId),
                            "$name cut at $cut, earlier conversations of $threadId",
                        )
                    }
                }
            }
        }

    @Test
    fun after_a_restart_the_first_open_folds_only_the_events_after_the_snapshot() =
        runTest {
            val log = LongSession.events(3_000, conversations = 5)
            val store = PageReads(InMemoryEventStore().apply { appendAll(log.take(2_000)) })
            // Guarded as the app's repository guards it, so the snapshot calls must pass through the guard.
            val guarded = GuardedEventStore(store)
            val before = SessionFolds(guarded, PAIRED, snapshots = snapshots(guarded))
            before.current(LongSession.SESSION_ID, PAIRED)
            advanceUntilIdle()
            store.appendAll(log.drop(2_000))
            store.readFrom.clear()

            // A new process: nothing in memory, the same cache.
            val after = SessionFolds(guarded, PAIRED, snapshots = snapshots(guarded))
            val state = after.current(LongSession.SESSION_ID, PAIRED)

            assertEquals(SessionReducer.fold(LongSession.SESSION_ID, log), state)
            assertEquals(2_000L, store.readFrom.min(), "the open read the cache from the snapshot on")
        }

    @Test
    fun a_snapshot_in_another_format_is_not_used_and_is_dropped() =
        runTest {
            val (store, stored) = cachedWithSnapshot()
            store.putSnapshot(StoredSnapshot(stored.sessionId, stored.lastSeq, "fold-0", stored.bytes), LIMITS)

            assertMiss(store)
        }

    @Test
    fun a_snapshot_that_does_not_decode_is_not_used_and_is_dropped() =
        runTest {
            val (store, stored) = cachedWithSnapshot()
            val broken =
                listOf(
                    stored.bytes.copyOf(stored.bytes.size / 2),
                    "not a snapshot".toByteArray(),
                    gzip("""{"anchor":{}}"""),
                    ByteArray(0),
                )
            for (bytes in broken) {
                store.putSnapshot(StoredSnapshot(stored.sessionId, stored.lastSeq, stored.format, bytes), LIMITS)

                assertMiss(store)
            }
        }

    @Test
    fun a_snapshot_with_a_renamed_or_missing_field_is_not_used() =
        runTest {
            val (store, stored) = cachedWithSnapshot()
            val json = Json.parseToJsonElement(GZIPInputStream(stored.bytes.inputStream()).reader().readText())
            val state = json.jsonObject.getValue("state").jsonObject
            val item =
                state
                    .getValue("timelines")
                    .jsonObject
                    .getValue("main")
                    .jsonArray
                    .first()
                    .jsonObject
            val changed =
                listOf(
                    // A field renamed: the snapshot holds a key this build does not write.
                    state.renamed("conversation_starts", "conversation_begins"),
                    // Required fields missing, at the top and in an item.
                    state.without("session_id"),
                    state.with("timelines", JsonObject(mapOf("main" to JsonArray(listOf(item.without("key")))))),
                    // A field missing that has a default: the fold no longer reaches the event it claims to.
                    state.without("last_seq"),
                )
            for (bad in changed) {
                val body = JsonObject(json.jsonObject + ("state" to bad)).toString()
                store.putSnapshot(StoredSnapshot(SESSION_ID, stored.lastSeq, stored.format, gzip(body)), LIMITS)

                assertMiss(store)
            }
        }

    @Test
    fun a_field_added_or_renamed_in_a_persisted_class_changes_the_format() {
        val shape = FoldSnapshots.shapeOf(Shape.serializer().descriptor)

        assertNotEquals(shape, FoldSnapshots.shapeOf(Renamed.serializer().descriptor))
        assertNotEquals(shape, FoldSnapshots.shapeOf(Added.serializer().descriptor))
        assertTrue(FoldSnapshots.FORMAT.startsWith("fold-1/"))
    }

    @Test
    fun a_snapshot_ahead_of_the_cached_events_is_not_used() =
        runTest {
            // The snapshot outlived the events it covers, as a damaged cache might leave it.
            val (shorter, _) = cachedWithSnapshot()
            shorter.loseEvents(SESSION_ID, afterSeq = 40)
            val (empty, _) = cachedWithSnapshot()
            empty.loseEvents(SESSION_ID)
            val (whole, _) = cachedWithSnapshot()

            assertMiss(shorter)
            assertMiss(empty)
            assertNotNull(snapshots(whole).restore(SESSION_ID, whole.lastSeq(SESSION_ID)))
        }

    @Test
    fun a_snapshot_is_not_kept_once_its_events_are_gone() =
        runTest {
            val (store, stored) = cachedWithSnapshot()
            store.forgetSession(SESSION_ID)

            store.putSnapshot(stored, LIMITS)

            assertNull(store.snapshot(SESSION_ID))
        }

    @Test
    fun a_snapshot_of_another_log_with_the_same_seqs_is_not_used() =
        runTest {
            val (_, stored) = cachedWithSnapshot()
            // Your server's log was reset and has as many events again, which the cache now holds.
            val reset = FastOpenTest.turns(SESSION_ID, count = 20, text = "Other", startMs = 1_770_000_000_000)
            val store = InMemoryEventStore().apply { appendAll(reset) }
            store.putSnapshot(stored, LIMITS)

            assertMiss(store)
        }

    @Test
    fun dropping_a_sessions_cache_drops_its_snapshot() =
        runTest {
            val (store, _) = cachedWithSnapshot()
            val folds = SessionFolds(store, PAIRED, snapshots = snapshots(store))

            folds.forget(SESSION_ID)
            store.forgetSession(SESSION_ID)

            assertNull(store.snapshot(SESSION_ID))
            assertEquals(SessionScreenState(SESSION_ID), folds.current(SESSION_ID, PAIRED))
        }

    @Test
    fun a_fold_kept_just_before_its_cache_was_dropped_is_never_written() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(LOG) }
            val folds = SessionFolds(store, PAIRED, snapshots = snapshots(store))
            folds.put(SessionReducer.fold(SESSION_ID, LOG), PAIRED)

            folds.forget(SESSION_ID)
            store.forgetSession(SESSION_ID)
            advanceUntilIdle()

            assertEquals(0, store.snapshotWrites)
        }

    @Test
    fun a_write_on_its_way_when_the_cache_is_dropped_does_not_land() =
        runTest {
            val inner = InMemoryEventStore().apply { appendAll(LOG) }
            lateinit var snapshots: FoldSnapshots
            // The writer reads the event the fold reached, and the cache is dropped and loaded again from a reset
            // log at that moment, before the snapshot is stored.
            val store =
                object : EventStore by inner {
                    override suspend fun eventsPage(
                        sessionId: String,
                        afterSeq: Long,
                        limit: Int,
                    ): List<Event> {
                        val page = inner.eventsPage(sessionId, afterSeq, limit)
                        snapshots.forget(sessionId)
                        inner.forgetSession(sessionId)
                        inner.appendAll(FastOpenTest.turns(SESSION_ID, count = 20, text = "Other"))
                        return page
                    }
                }
            snapshots = snapshots(store)

            snapshots.save(SessionReducer.fold(SESSION_ID, LOG))
            advanceUntilIdle()

            assertEquals(0, inner.snapshotWrites)
        }

    @Test
    fun folds_kept_a_moment_apart_are_written_once() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(LOG) }
            val snapshots = snapshots(store)

            // A load ends, and the view closes a second later.
            snapshots.save(SessionReducer.fold(SESSION_ID, LOG.take(60)))
            advanceTimeBy(1.seconds)
            for (n in 61..LOG.size) snapshots.save(SessionReducer.fold(SESSION_ID, LOG.take(n)))
            advanceUntilIdle()

            assertEquals(1, store.snapshotWrites)
            assertEquals(LOG.size.toLong(), store.snapshot(SESSION_ID)?.lastSeq)
        }

    @Test
    fun a_fold_ahead_of_the_cache_is_not_written() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(LOG.take(40)) }

            snapshots(store).save(SessionReducer.fold(SESSION_ID, LOG))
            advanceUntilIdle()

            assertEquals(0, store.snapshotWrites)
        }

    @Test
    fun a_fold_too_big_to_keep_in_memory_is_not_written_either() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(LOG) }
            val fold = SessionReducer.fold(SESSION_ID, LOG)
            val folds =
                SessionFolds(store, PAIRED, budgetBytes = fold.estimatedBytes() - 1, snapshots = snapshots(store))

            folds.put(fold, PAIRED)
            advanceUntilIdle()

            assertEquals(0, store.snapshotWrites)
        }

    @Test
    fun the_snapshots_written_longest_ago_go_first_when_they_pass_their_limits() {
        val sizes = listOf("newest" to 10L, "middle" to 10L, "older" to 10L, "oldest" to 1L)

        assertEquals(listOf("older", "oldest"), SnapshotLimits(sessions = 8, bytes = 25).over(sizes))
        assertEquals(listOf("oldest"), SnapshotLimits(sessions = 3, bytes = 100).over(sizes))
        assertEquals(emptyList(), SnapshotLimits(sessions = 4, bytes = 31).over(sizes))
    }

    private suspend fun TestScope.cachedWithSnapshot(): Pair<InMemoryEventStore, StoredSnapshot> {
        val store = InMemoryEventStore().apply { appendAll(LOG) }
        snapshots(store).save(SessionReducer.fold(SESSION_ID, LOG.take(60)))
        advanceUntilIdle()
        return store to checkNotNull(store.snapshot(SESSION_ID))
    }

    /** No snapshot is used for [store], it is dropped, and the session folds its cache from the start as before. */
    private suspend fun TestScope.assertMiss(store: InMemoryEventStore) {
        val cachedTo = store.lastSeq(SESSION_ID)
        assertNull(snapshots(store).restore(SESSION_ID, cachedTo))
        assertNull(store.snapshot(SESSION_ID), "a snapshot that cannot be used is dropped")
        val folds = SessionFolds(store, PAIRED, snapshots = snapshots(store))
        assertEquals(SessionReducer.fold(SESSION_ID, store.events(SESSION_ID)), folds.current(SESSION_ID, PAIRED))
    }

    private fun TestScope.snapshots(store: EventStore) =
        // The test's own scope, so advanceUntilIdle runs the writer to its end.
        FoldSnapshots(store, this, StandardTestDispatcher(testScheduler), LIMITS)

    /** A store that notes where each page read starts. */
    private class PageReads(
        private val store: InMemoryEventStore,
    ) : EventStore by store {
        val readFrom = mutableListOf<Long>()

        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ): List<Event> {
            if (limit > 1) readFrom += afterSeq
            return store.eventsPage(sessionId, afterSeq, limit)
        }
    }

    // Three versions of one persisted class, under the same serial name, as two builds of the app would have it.
    @Serializable
    @SerialName("shape")
    private class Shape(
        @SerialName("seq") val seq: Long,
    )

    @Serializable
    @SerialName("shape")
    private class Renamed(
        @SerialName("last_seq") val seq: Long,
    )

    @Serializable
    @SerialName("shape")
    private class Added(
        @SerialName("seq") val seq: Long,
        @SerialName("starts") val starts: List<Long> = emptyList(),
    )

    private companion object {
        const val PAIRED = "https://bridge.example.ts.net"
        const val SESSION_ID = "ses_0"
        val LOG = FastOpenTest.turns(SESSION_ID, count = 20)
        val LIMITS = FoldSnapshots.DEFAULT_LIMITS

        fun logs(): Map<String, List<Event>> =
            listOf(
                "recorded/with-subagents.events.jsonl",
                "recorded/child-approval.events.jsonl",
                "recorded/approval-turn-cancel.events.jsonl",
                "recorded/resume.events.jsonl",
                "handwritten/subagent-and-unknown.jsonl",
                "handwritten/turn-with-approval.jsonl",
            ).associateWith { fixture(it) } +
                mapOf(
                    "mixed" to MixedSession.events(),
                    "long" to LongSession.events(1_500, conversations = 4),
                )

        // Every cut of a short log; about forty spread over a long one, each between two events of one turn.
        fun cuts(size: Int): IntProgression = if (size <= 100) 1..size else 1..size step size / 40

        fun fixture(name: String): List<Event> =
            checkNotNull(FoldSnapshotsTest::class.java.getResource("/events/$name"))
                .readText()
                .lines()
                .filter { it.isNotBlank() }
                .map { protocolJson.decodeFromString(Event.serializer(), it) }

        fun JsonObject.without(key: String) = JsonObject(this - key)

        fun JsonObject.with(
            key: String,
            value: JsonElement,
        ) = JsonObject(this + (key to value))

        fun JsonObject.renamed(
            from: String,
            to: String,
        ) = JsonObject(this - from + (to to getValue(from)))

        fun gzip(text: String): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(text.toByteArray()) }
            return out.toByteArray()
        }
    }
}
