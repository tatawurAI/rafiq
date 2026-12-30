package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.tmux.PaneInfo
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** Every busy session polls the agent's status, and one run of the agent list serves all of them. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedStatusesTest {
    /** Tmux session name to its pane and agent pid. */
    private val panes = (1..4).associate { "app-$it" to ("%$it" to 4_000L + it) }

    /** The listed tmux sessions, each with its main thread. */
    private inner class Log : ReaderLog {
        override suspend fun append(
            sessionId: String,
            payload: EventPayload,
        ) = Unit

        override suspend fun session(sessionId: String): Session? =
            sessionId.removePrefix("tmux-").takeIf { it in panes }?.let { name ->
                Session(sessionId, "claude-code", "/work/$name", name, AgentState.DONE, 1, 1, terminal = true)
            }

        override suspend fun threads(sessionId: String): List<AgentThread> =
            listOf(AgentThread("main", sessionId, null, ThreadKind.MAIN, sessionId, AgentState.DONE))

        override suspend fun lastSeq(sessionId: String): Long = 0

        override suspend fun agentMessagesAfter(
            sessionId: String,
            afterSeq: Long,
        ): List<Pair<String, String>> = emptyList()

        override suspend fun hasChat(
            sessionId: String,
            threadId: String,
        ): Boolean = false
    }

    /** One pane with Claude in it per session. */
    private inner class Panes : PaneIo {
        private val fake = FakePaneIo()

        override suspend fun panes(): List<PaneInfo> =
            panes.map { (name, pane) -> PaneInfo(name, pane.first, 100, "/work/$name", true) }

        override suspend fun socketPath(): String = SOCKET

        override suspend fun agentPids(panes: List<PaneInfo>): Map<String, List<Long>> =
            this@SharedStatusesTest.panes.values.associate { (pane, pid) -> pane to listOf(pid) }

        override suspend fun capture(paneId: String): String? = fake.capture(paneId)

        override suspend fun paste(
            paneId: String,
            text: String,
        ) = fake.paste(paneId, text)

        override suspend fun pressEnter(paneId: String) = fake.pressEnter(paneId)

        override suspend fun runsAgent(
            paneId: String,
            agentPid: Long,
        ) = true
    }

    @Test
    fun four_sessions_waiting_on_you_run_the_agent_list_once_per_poll_interval() =
        runTest {
            var runs = 0
            // Waiting on you keeps every session polling without reading its screen.
            val statuses =
                AgentStatusSource {
                    runs++
                    panes.values.associate { (_, pid) -> pid to AgentStatus(pid, AgentStatus.WAITING) }
                }
            val reader = reader(Log(), Panes(), statuses, allows = { it in panes })
            for ((pane, pid) in panes.values) {
                reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "hello"), pane = pane, pid = pid))
            }
            runCurrent()
            val before = runs

            val intervals = 10
            advanceTimeBy(ReaderTiming().poll.inWholeMilliseconds * intervals)
            runCurrent()

            val polled = runs - before
            assertTrue(polled > 0, "the sessions stopped polling")
            assertTrue(polled <= intervals + 1, "$polled runs of the agent list in $intervals intervals")
        }
}
