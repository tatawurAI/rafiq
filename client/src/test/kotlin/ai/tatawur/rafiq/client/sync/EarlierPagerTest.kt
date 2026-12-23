package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.EARLIER_WINDOW_BYTES
import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.LongSession
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.chatTimeline
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Load older" and "Load newer" move an open earlier conversation's window within its budget (issue #168). */
class EarlierPagerTest {
    @Test
    fun paging_back_through_a_long_session_never_holds_more_than_the_window_budget() =
        pageBack(LongSession.events(100_000))

    // One earlier conversation several windows long: each page starts and ends inside it.
    @Test
    fun paging_back_through_one_huge_conversation_never_holds_more_than_the_window_budget() =
        pageBack(LongSession.events(40_000, conversations = 2))

    private fun pageBack(events: List<Event>) =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(events) }
            val state = SessionFolds(store, PAIRED).current(LongSession.SESSION_ID, PAIRED)
            val messages = state.earlier.getValue("main").messages

            var window = store.earlierHistory(state, "main")
            var pages = 1
            while (window.hasOlder) {
                val older = store.earlierOlder(state, window)
                assertTrue(older.fromSeq < window.fromSeq, "a page of older items moves the window back")
                window = older
                pages++
                assertWithinBudget(window, EARLIER_WINDOW_BYTES)
                assertCounted(window, messages)
                assertHiddenAsTheLogHasThem(window, events)
            }

            assertTrue(pages > 2, "the session takes more than the window, so the window had to let newer items go")
            assertTrue(window.hasNewer)
            assertTrue(window.newerHidden > 0)
            assertNotNull(window.mainItems().singleOrNull { it.key == "user:0" }, "paging back reaches the start")
        }

    @Test
    fun a_card_that_started_before_the_window_shows_its_later_state_when_it_comes_into_view() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(longStep) }
            val state = SessionReducer.fold(SESSION, longStep)

            var window = store.earlierHistory(state, "main", pageBytes = PAGE_BYTES)
            assertTrue(window.mainItems().none { it.key == "call_long" }, "the step started before the first page")
            while (window.hasOlder && window.mainItems().none { it.key == "call_long" }) {
                window = store.earlierOlder(state, window, PAGE_BYTES, WINDOW_BYTES)
            }

            val step = window.mainItems().single { it.key == "call_long" } as TimelineItem.Tool
            assertEquals(ToolCallStatus.COMPLETED, step.status)
            assertEquals("BUILD SUCCESSFUL", step.output)
        }

    @Test
    fun load_newer_after_the_window_let_newer_messages_go_gives_them_back() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(longStep) }
            val state = SessionReducer.fold(SESSION, longStep)
            val messages = state.earlier.getValue("main").messages
            val first = store.earlierHistory(state, "main", pageBytes = PAGE_BYTES)

            var window = first
            while (window.hasOlder) window = store.earlierOlder(state, window, PAGE_BYTES, WINDOW_BYTES)
            assertTrue(window.hasNewer, "the oldest window let the newest messages go")
            assertFalse(window.mainItems().any { it.key == "m19" })
            assertTrue(window.newerHidden > 0)
            assertCounted(window, messages)
            assertHiddenAsTheLogHasThem(window, longStep)
            val seen = window.messageKeys().toMutableSet()

            var reads = 0
            while (window.hasNewer) {
                window = store.earlierNewer(state, window, PAGE_BYTES, WINDOW_BYTES)
                reads++
                assertWithinBudget(window, WINDOW_BYTES)
                assertCounted(window, messages)
                assertHiddenAsTheLogHasThem(window, longStep)
                seen += window.messageKeys()
                assertTrue(reads < MAX_READS, "Load newer stops at the current conversation")
            }

            assertEquals(0, window.newerHidden)
            assertEquals(first.messageKeys(), window.messageKeys().filter { it in first.messageKeys() })
            assertTrue(window.mainItems().any { it.key == "m19" })
            assertEquals((0 until MESSAGES).map { "m$it" }.toSet(), seen)
            // The chat shows "Load newer" only while there is something newer to read.
            assertTrue(state.chatTimeline("main", expanded = true, window).none { it is TimelineItem.EarlierNewer })
        }

    @Test
    fun the_open_row_offers_load_older_and_load_newer_with_their_counts() =
        runTest {
            val store = InMemoryEventStore().apply { appendAll(longStep) }
            val state = SessionReducer.fold(SESSION, longStep)
            var window = store.earlierHistory(state, "main", pageBytes = PAGE_BYTES)
            window = store.earlierOlder(state, window, PAGE_BYTES, WINDOW_BYTES)
            window = store.earlierOlder(state, window, PAGE_BYTES, WINDOW_BYTES)

            val chat = state.chatTimeline("main", expanded = true, window)

            val row = chat.first() as TimelineItem.EarlierConversation
            assertTrue(row.hasOlder)
            assertEquals(window.olderHidden, row.notShown)
            val end = chat.filterIsInstance<TimelineItem.EarlierNewer>().single()
            assertEquals(window.newerHidden, end.notShown)
            // "Load newer" sits between the window and the current conversation.
            val endAt = chat.indexOf(end)
            assertTrue(chat.take(endAt).drop(1).all { it.seq < window.untilSeq })
            assertEquals("now", chat[endAt + 1].key)
        }

    @Test
    fun load_older_is_offered_while_a_subagent_has_older_items_than_the_window() =
        runTest {
            val sub = AgentThread("sub-1", SESSION, "main", ThreadKind.SUBAGENT, "sub-1")
            val log =
                buildList<EventPayload> {
                    add(EventPayload.ThreadUpdated(AgentThread("main", SESSION, null, ThreadKind.MAIN, "main")))
                    add(EventPayload.ThreadUpdated(sub))
                    repeat(MESSAGES) { add(say("s$it", "sub-1")) }
                    add(say("m0"))
                    add(EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR))
                    add(say("now"))
                }.mapIndexed { i, payload -> Event(SESSION, i + 1L, 1_000L * (i + 1), payload) }
            val store = InMemoryEventStore().apply { appendAll(log) }
            val state = SessionReducer.fold(SESSION, log)

            var window = store.earlierHistory(state, "main", pageBytes = PAGE_BYTES)
            assertTrue(window.hasOlder, "the subagent's oldest items are not in the first page")
            while (window.hasOlder) window = store.earlierOlder(state, window, PAGE_BYTES, WINDOW_BYTES)

            assertTrue(window.timelines["sub-1"].orEmpty().any { it.key == "s0" }, "paging back reaches them")
        }

    private fun assertWithinBudget(
        window: EarlierHistory,
        budgetBytes: Long,
    ) {
        val bytes = window.timelines.values.sumOf { it.estimatedBytes() }
        assertTrue(bytes <= budgetBytes, "the window holds $bytes bytes, over its budget of $budgetBytes")
    }

    // Every earlier message is either shown, or counted behind "Load older" or "Load newer".
    private fun assertCounted(
        window: EarlierHistory,
        messages: Int,
    ) {
        assertEquals(messages, window.messageKeys().size + window.olderHidden + window.newerHidden)
    }

    // Counted from the log itself: the main thread's earlier messages created before the window are behind "Load
    // older", and those created at or after its end, up to the current conversation, behind "Load newer".
    private fun assertHiddenAsTheLogHasThem(
        window: EarlierHistory,
        events: List<Event>,
    ) {
        val created =
            events
                .filter { it.seq < window.start }
                .mapNotNull { event ->
                    (event.payload as? EventPayload.Message)?.takeIf { it.threadId == "main" }?.let {
                        it.id to
                            event.seq
                    }
                }.distinctBy { it.first }
                .map { it.second }
        assertEquals(created.count { it < window.fromSeq }, window.olderHidden, "older messages not shown")
        assertEquals(created.count { it >= window.untilSeq }, window.newerHidden, "newer messages not shown")
    }

    private fun EarlierHistory.mainItems() = timelines["main"].orEmpty()

    private fun EarlierHistory.messageKeys() = mainItems().filterIsInstance<TimelineItem.Message>().map { it.key }

    private companion object {
        const val SESSION = "ses_pager"
        const val PAIRED = "https://bridge.example.ts.net"
        const val MESSAGES = 20
        const val MAX_READS = 50

        // Each message is one item and 200 characters: about 1,400 bytes by the estimate. A page holds about five.
        const val PAGE_BYTES = 7_500L
        const val WINDOW_BYTES = 15_000L

        // A step that starts first and finishes last, around twenty messages, before a new conversation.
        val longStep: List<Event> =
            buildList<EventPayload> {
                add(EventPayload.ThreadUpdated(AgentThread("main", SESSION, null, ThreadKind.MAIN, "main")))
                add(
                    EventPayload.ToolCall(
                        "call_long",
                        "main",
                        ToolCallKind.COMMAND,
                        "./gradlew build",
                        status = ToolCallStatus.IN_PROGRESS,
                    ),
                )
                repeat(MESSAGES) { add(say("m$it")) }
                add(
                    EventPayload.ToolCall(
                        "call_long",
                        "main",
                        ToolCallKind.COMMAND,
                        "./gradlew build",
                        "BUILD SUCCESSFUL",
                        ToolCallStatus.COMPLETED,
                    ),
                )
                add(EventPayload.ConversationStarted("main", ConversationStartReason.CLEAR))
                add(say("now"))
            }.mapIndexed { i, payload -> Event(SESSION, i + 1L, 1_000L * (i + 1), payload) }

        fun say(
            id: String,
            threadId: String = "main",
        ): EventPayload =
            EventPayload.Message(id, threadId, MessageRole.AGENT, listOf(ContentBlock.Markdown("x".repeat(200))))
    }
}
