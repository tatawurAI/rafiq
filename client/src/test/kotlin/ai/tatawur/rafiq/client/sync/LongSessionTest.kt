package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.EARLIER_PAGE_BYTES
import ai.tatawur.rafiq.client.LongSession
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.chatTimeline
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A session whose cache holds a week of conversations opens within a bounded amount of memory (issue #152). */
class LongSessionTest {
    private val events = LongSession.events(100_000)
    private val lastMarker = LongSession.markers(events).last()

    @Test
    fun a_long_session_holds_only_its_current_conversation_and_keeps_its_fold() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(events) }
            val folds = SessionFolds(store, PAIRED)

            val state = folds.current(LongSession.SESSION_ID, PAIRED)

            assertEquals(events.last().seq, state.lastSeq)
            assertTrue(
                state.estimatedBytes() < CONVERSATION_BOUND_BYTES,
                "the fold holds ${state.estimatedBytes()} bytes, more than one conversation's worth",
            )
            assertNotNull(folds.peek(LongSession.SESSION_ID), "a reopen starts from the kept fold")
            val chat = state.chatTimeline("main", expanded = false)
            val row = chat.first() as TimelineItem.EarlierConversation
            assertEquals(earlierMessages(), row.messages)
            // The port and the approval of the first conversation are still live, so they stay in the chat.
            val approval = chat.single { it.key == LongSession.APPROVAL_TOOL } as TimelineItem.Tool
            assertNotNull(approval.approval)
            assertTrue(chat.any { it is TimelineItem.PortOpened && it.port == LongSession.PORT })
            assertEquals(1, state.openApprovals.size)
        }

    @Test
    fun one_huge_earlier_conversation_opens_its_newest_part_within_the_budget() =
        runTest {
            val two = LongSession.events(100_000, conversations = 2)
            val marker = LongSession.markers(two).single()
            val store = PageWatch(InMemoryEventStore().apply { appendAll(two) })
            val state = SessionFolds(store, PAIRED).current(LongSession.SESSION_ID, PAIRED)

            val history = store.earlierHistory(state, "main")

            val read = history.timelines.values.flatten()
            assertTrue(read.sumOf { it.estimatedBytes() } <= EARLIER_PAGE_BYTES)
            assertTrue(store.largestRead <= CACHE_PAGE, "one read returned ${store.largestRead} rows")
            val messages = two.count { it.seq < marker && (it.payload as? EventPayload.Message)?.threadId == "main" }
            val shown = history.timelines["main"].orEmpty().count { it is TimelineItem.Message }
            assertTrue(shown > 0 && history.notShown > 0)
            assertEquals(messages, shown + history.notShown)
            // What is shown is the end of the conversation, up to the marker.
            assertTrue(read.maxOf { it.seq } > marker - 100)
        }

    @Test
    fun opening_a_long_session_reads_its_cache_a_page_at_a_time_and_a_reopen_reads_none_of_it_again() =
        runTest {
            val store = PageWatch(InMemoryEventStore().apply { appendAll(events) })
            val repository = repository(store)

            val opened = repository.ready()
            val firstReads = store.rowsRead
            repository.ready()

            assertEquals(events.last().seq, opened.lastSeq)
            assertTrue(store.largestRead <= CACHE_PAGE, "one read returned ${store.largestRead} rows")
            assertTrue(store.rowsRead - firstReads <= 1, "a reopen read ${store.rowsRead - firstReads} rows")
        }

    @Test
    fun an_earlier_conversation_of_a_long_session_opens_with_its_newest_items_within_a_budget() =
        runTest {
            val store = PageWatch(InMemoryEventStore().apply { appendAll(events) })
            val repository = repository(store)
            val state = repository.ready()

            val history = repository.earlierConversation(state, "main")
            val shown = state.chatTimeline("main", expanded = true, history)

            val row = shown.first() as TimelineItem.EarlierConversation
            val earlier = shown.drop(1).filter { it.seq < lastMarker }
            assertTrue(earlier.isNotEmpty())
            assertTrue(history.timelines.values.sumOf { it.estimatedBytes() } <= EARLIER_PAGE_BYTES)
            assertTrue(store.largestRead <= CACHE_PAGE, "one read returned ${store.largestRead} rows")
            // The newest earlier conversation is shown up to the marker that ended it; the oldest are left out.
            val previousMarker = LongSession.markers(events).dropLast(1).last()
            assertTrue(earlier.any { it.seq > previousMarker })
            assertEquals(earlierMessages(), earlier.count { it is TimelineItem.Message } + row.notShown)
            assertTrue(row.notShown > 0)
        }

    private fun earlierMessages() =
        events.count { it.seq < lastMarker && (it.payload as? EventPayload.Message)?.threadId == "main" }

    private fun TestScope.repository(store: EventStore) =
        SyncingSessionRepository(
            http = UpToDate(events),
            source = { _, _ ->
                flow {
                    emit(SocketFrame.Opened)
                    awaitCancellation()
                }
            },
            store = store,
            conditions = FakeConditions(),
            credentials = pairedWith(),
            scope = backgroundScope,
            work = StandardTestDispatcher(testScheduler),
            nowMs = { testScheduler.currentTime },
            random = Random(seed = 1),
        )

    private suspend fun SyncingSessionRepository.ready(): SessionScreenState =
        (openSession(LongSession.SESSION_ID).first { it is SessionLoad.Ready } as SessionLoad.Ready).state

    /** Your server, with nothing newer than the cache: it answers the events after the asked `seq`. */
    private class UpToDate(
        private val log: List<Event>,
    ) : HttpTransport {
        override suspend fun execute(request: HttpRequest): HttpResponse {
            val after = request.url.substringAfter("after=").toLong()
            val rest = log.filter { it.seq > after }
            val body = SessionBacklog(rest, rest.lastOrNull()?.seq ?: after, more = false)
            return HttpResponse(OK, protocolJson.encodeToString(SessionBacklog.serializer(), body))
        }
    }

    /** A cache that notes how many rows each read returns, the largest and all together. */
    private class PageWatch(
        private val store: InMemoryEventStore,
    ) : EventStore by store {
        var largestRead = 0
        var rowsRead = 0

        override suspend fun events(sessionId: String) = store.events(sessionId).also(::noted)

        override suspend fun eventsAfter(
            sessionId: String,
            afterSeq: Long,
        ) = store.eventsAfter(sessionId, afterSeq).also(::noted)

        override suspend fun eventsPage(
            sessionId: String,
            afterSeq: Long,
            limit: Int,
        ) = store.eventsPage(sessionId, afterSeq, limit).also(::noted)

        private fun noted(rows: List<Event>) {
            largestRead = maxOf(largestRead, rows.size)
            rowsRead += rows.size
        }
    }

    private companion object {
        const val PAIRED = "https://bridge.example.ts.net"
        const val OK = 200

        // One of the 21 conversations holds about 9 MiB by the estimate. Two leave room for live cards.
        const val CONVERSATION_BOUND_BYTES = 20L * 1024 * 1024
    }
}
