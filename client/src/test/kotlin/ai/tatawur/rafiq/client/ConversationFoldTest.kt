package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.ConversationStartReason
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How the chat folds a thread's earlier conversations, and which tabs it hides with them. */
class ConversationFoldTest {
    private val session = Session("ses_1", "fake", "/work/weather-app", "weather-app", AgentState.DONE, 1, 1)
    private val opening =
        listOf(
            EventPayload.SessionUpdated(session),
            EventPayload.ThreadUpdated(thread("main", ThreadKind.MAIN)),
            EventPayload.ThreadUpdated(thread("pane-1", ThreadKind.WORKER, parent = "main")),
        )

    private fun fold(payloads: List<EventPayload>) =
        SessionReducer.fold("ses_1", payloads.mapIndexed { i, payload -> Event("ses_1", i + 1L, 0, payload) })

    private fun thread(
        id: String,
        kind: ThreadKind,
        parent: String? = null,
        status: AgentState = AgentState.DONE,
    ) = AgentThread(id, "ses_1", parent, kind, id, status)

    private fun say(
        id: String,
        threadId: String = "main",
    ) = EventPayload.Message(id, threadId, MessageRole.AGENT, listOf(ContentBlock.Markdown(id)))

    private fun started(threadId: String = "main") =
        EventPayload.ConversationStarted(threadId, ConversationStartReason.CLEAR)

    private fun keys(items: List<TimelineItem>) = items.map { it.key }

    @Test
    fun two_conversations_in_a_row_fold_into_one_row_that_opens_in_order() {
        val state = fold(opening + say("a") + started() + say("b") + started() + say("c"))

        assertEquals(listOf("earlier:main", "c"), keys(state.chatTimeline("main", expanded = false)))
        assertEquals(listOf("earlier:main", "a", "b", "c"), keys(state.chatTimeline("main", expanded = true)))
        assertEquals(
            2,
            (state.chatTimeline("main", expanded = false).first() as TimelineItem.EarlierConversation).messages,
        )
    }

    @Test
    fun a_new_conversation_in_one_pane_does_not_fold_another() {
        val state =
            fold(opening + say("main-old") + say("pane-old", "pane-1") + started("pane-1") + say("pane-new", "pane-1"))

        assertEquals(listOf("main-old"), keys(state.chatTimeline("main", expanded = false)))
        assertEquals(listOf("earlier:pane-1", "pane-new"), keys(state.chatTimeline("pane-1", expanded = false)))
    }

    // Opening is view state. A conversation that starts after you opened the row folds it again.
    @Test
    fun an_opened_earlier_conversation_folds_again_when_a_newer_one_starts() {
        val once = fold(opening + say("a") + started() + say("b"))
        val opened = once.toggleEarlier("main", emptyMap())
        assertTrue(once.earlierExpanded("main", opened))
        assertEquals(emptyMap(), once.toggleEarlier("main", opened))

        val twice = fold(opening + say("a") + started() + say("b") + started())

        assertFalse(twice.earlierExpanded("main", opened))
        assertFalse(twice.earlierExpanded("pane-1", opened), "a thread with no conversation start has nothing open")
        assertEquals(opened, twice.toggleEarlier("pane-1", opened))
    }

    @Test
    fun cards_you_can_still_act_on_stay_out_of_the_fold() {
        val state =
            fold(
                opening +
                    EventPayload.SessionPortsChanged(
                        listOf(OpenPort(5173, "node - 5173"), OpenPort(8000, "python3 - 8000")),
                    ) +
                    EventPayload.PreviewAvailable("p-open", "https://example.test", "node - 5173", 5173) +
                    EventPayload.PreviewAvailable("p-gone", "https://example.test", "python3 - 8000", 8000) +
                    EventPayload.PreviewEnded("p-gone") +
                    EventPayload.SessionPortsChanged(listOf(OpenPort(5173, "node - 5173"))) +
                    say("a") +
                    started(),
            )

        val shown = keys(state.chatTimeline("main", expanded = false))

        assertEquals(listOf("earlier:main", "port:4:5173", "preview:p-open"), shown)
    }

    @Test
    fun a_subagent_of_an_ended_conversation_shows_again_when_it_works_again() {
        val sub = thread("sub-a1", ThreadKind.SUBAGENT, parent = "main")
        val ended = fold(opening + EventPayload.ThreadUpdated(sub) + say("a") + started())
        assertEquals(setOf("sub-a1"), ended.hiddenThreads(emptyMap()))

        val back =
            fold(
                opening + EventPayload.ThreadUpdated(sub) + say("a") + started() +
                    EventPayload.ThreadUpdated(sub.copy(status = AgentState.WORKING)),
            )

        assertEquals(emptySet(), back.hiddenThreads(emptyMap()))
    }
}
