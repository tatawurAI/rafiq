package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.LongSession
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

/**
 * What the first open after a restart costs with a fold snapshot and without, for a 50,000-event session: restoring
 * the snapshot against folding the whole cache. The cache here keeps each event as its JSON and decodes it on read,
 * as the app's cache does. Not a gate: it prints its numbers. Run it with
 *
 * `RAFIQ_BENCH=1 timeout 900 ./gradlew :client:test --tests '*FoldSnapshotBench*' --rerun -i`
 */
@EnabledIfEnvironmentVariable(named = "RAFIQ_BENCH", matches = "1")
class FoldSnapshotBench {
    @Test
    fun restoring_a_snapshot_against_folding_the_cache() =
        runBlocking {
            for ((conversations, varied) in listOf(21 to false, 1 to false, 21 to true, 1 to true)) {
                val events = LongSession.events(EVENTS, conversations).let { if (varied) varied(it) else it }
                val store = JsonEventStore(events)
                val full = store.foldCached(SessionScreenState(LongSession.SESSION_ID))
                val anchor = store.eventsPage(LongSession.SESSION_ID, full.lastSeq - 1, 1).single()
                val encoded = measureTimedValue { FoldSnapshots.encode(SnapshotBody(anchor, full)) }
                store.putSnapshot(
                    StoredSnapshot(full.sessionId, full.lastSeq, FoldSnapshots.FORMAT, encoded.value),
                    FoldSnapshots.DEFAULT_LIMITS,
                )
                val snapshots = FoldSnapshots(store, CoroutineScope(Dispatchers.Default), Dispatchers.Default)

                val refold = median { store.foldCached(SessionScreenState(LongSession.SESSION_ID)) }
                val restore =
                    median {
                        val restored = checkNotNull(snapshots.restore(LongSession.SESSION_ID, full.lastSeq))
                        store.foldCached(restored).also { assertEquals(full, it) }
                    }

                println(
                    "FoldSnapshotBench $EVENTS events, $conversations conversation(s), " +
                        (if (varied) "varied output: " else "repeated output: ") +
                        "refold ${refold}ms, restore ${restore}ms, " +
                        "snapshot ${encoded.value.size / KIB} KiB, " +
                        "written in ${encoded.duration.inWholeMilliseconds}ms, " +
                        "fold estimate ${full.estimatedBytes() / KIB} KiB",
                )
            }
        }

    /**
     * [events] with every tool output made of random letters and spaces, which compresses worse than real output, so
     * the snapshot's size is an upper bound. The generator repeats one string, which compresses to almost nothing.
     */
    private fun varied(events: List<Event>): List<Event> {
        val random = Random(SEED)
        val letters = "abcdefghijklmnopqrstuvwxyz     "
        return events.map { event ->
            val call = event.payload as? EventPayload.ToolCall
            val output = call?.output ?: return@map event
            event.copy(payload = call.copy(output = String(CharArray(output.length) { letters.random(random) })))
        }
    }

    private suspend fun median(block: suspend () -> Unit): Long {
        repeat(WARM_UP) { block() }
        val times = List(RUNS) { measureTimedValue { block() }.duration.inWholeMilliseconds }
        return times.sorted()[RUNS / 2]
    }

    /** A cache that keeps each event's payload as JSON, as the app's does, and holds one snapshot per session. */
    private class JsonEventStore(
        events: List<Event>,
    ) : EventStore {
        private val rows =
            events.map { it to protocolJson.encodeToString(EventPayload.serializer(), it.payload) }
        private val snapshots = mutableMapOf<String, StoredSnapshot>()

        override suspend fun events(sessionId: String) = eventsPage(sessionId, 0, Int.MAX_VALUE)

        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ): List<Event> =
            rows
                .subList(afterSeq.toInt().coerceAtMost(rows.size), minOf(rows.size.toLong(), afterSeq + limit).toInt())
                .map { (event, json) -> event.copy(payload = decode(json)) }

        private fun decode(json: String) = protocolJson.decodeFromString(EventPayload.serializer(), json)

        override suspend fun lastSeq(sessionId: String) = rows.size.toLong()

        override suspend fun snapshot(sessionId: String) = snapshots[sessionId]

        override suspend fun putSnapshot(
            snapshot: StoredSnapshot,
            limits: SnapshotLimits,
        ) {
            snapshots[snapshot.sessionId] = snapshot
        }

        override suspend fun forgetSession(sessionId: String) = Unit

        override suspend fun append(event: Event) = Unit

        override suspend fun summaries() = emptyList<SessionSummary>()

        override suspend fun replaceSummaries(summaries: List<SessionSummary>) = Unit

        override suspend fun clear() = Unit
    }

    private companion object {
        const val EVENTS = 50_000
        const val WARM_UP = 3
        const val RUNS = 5
        const val KIB = 1024
        const val SEED = 7
    }
}
