package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * The subagents of one Claude pane, each on a thread of its own under the pane's thread, as the ACP adapter shows
 * them. Claude Code names a subagent in its hooks by `agent_id` and `agent_type`: `SubagentStart` opens the
 * thread, the tool events fired inside it carry the same id, and `SubagentStop` brings its last text.
 *
 * The pane's thread gets one short line when a subagent starts and one when it ends, so it still reads as a story.
 * Claude Code's own helpers, such as the one that suggests your next prompt or the one behind /compact, report an
 * empty type, or the type of the pane's own agent, and are not shown.
 *
 * A subagent whose start the bridge missed, for example because it restarted, gets its thread from the first event
 * that names it. One whose stop never comes is settled by [settle] when its agent ends or the pane goes.
 */
@Suppress("TooManyFunctions") // One handler per subagent hook and the small builders they share.
internal class PaneSubagents(
    private val sessionId: String,
    private val parentThreadId: () -> String,
    /** Threads an earlier run of the bridge wrote, by thread id, so a late event keeps the title they had. */
    private val stored: (threadId: String) -> AgentThread?,
    private val out: suspend (EventPayload) -> Unit,
) {
    /** One subagent the bridge shows. */
    class Subagent(
        val agentId: String,
        val threadId: String,
        val agentType: String,
        var description: String?,
        var status: AgentState,
        var startedAtMs: Long?,
    ) {
        /** Counts the times it started, so a subagent resumed later writes new lines rather than replacing old ones. */
        var run: Int = 1

        /**
         * True once its own `SubagentStop` came. Claude Code still lists it as running for a while after that, so
         * only a new event from inside it, or its start, makes it work again.
         */
        var reportedStop: Boolean = false
    }

    private val byId = LinkedHashMap<String, Subagent>()

    /** Descriptions learned before the subagent's start arrived, by agent id. */
    private val descriptions = LinkedHashMap<String, String>()

    /** The type of the pane's own agent when it runs with `--agent`. Its internal helpers report that type. */
    var ownAgentType: String? = null

    /** The subagents the bridge shows, in the order they started. */
    val all: Collection<Subagent> get() = byId.values

    /** How many subagents are working now. */
    val workingCount: Int get() = byId.values.count { it.status == AgentState.WORKING }

    /** Whether a subagent of [agentType] is one to show, rather than one of Claude Code's own helpers. */
    fun shows(agentType: String?): Boolean = !agentType.isNullOrBlank() && agentType != ownAgentType

    /**
     * The thread for an event fired inside the subagent [agentId], or null when the event belongs on the pane's
     * own thread. A subagent the bridge has not seen start gets its thread now.
     */
    suspend fun threadFor(
        agentId: String?,
        agentType: String?,
        atMs: Long,
    ): String? {
        val known = agentId?.let(byId::get)
        return when {
            agentId == null -> {
                null
            }

            known != null -> {
                if (known.status != AgentState.WORKING) reopen(known, atMs)
                known.threadId
            }

            shows(agentType) -> {
                open(agentId, checkNotNull(agentType), null, atMs, announce = false).threadId
            }

            else -> {
                null
            }
        }
    }

    /** `SubagentStart`. [description] is what the main agent asked for, when the bridge could tell. */
    suspend fun start(
        agentId: String,
        agentType: String?,
        description: String?,
        atMs: Long,
    ) {
        if (!shows(agentType)) return
        val sub = byId[agentId]
        if (sub == null) {
            open(agentId, checkNotNull(agentType), description, atMs, announce = true)
        } else if (sub.status != AgentState.WORKING) {
            reopen(sub, atMs)
        }
    }

    /**
     * `SubagentStop`: the thread is done and the subagent's last text is its reply. A stop with no id, from a
     * Claude Code that does not send one, puts the reply on the pane's thread under the subagent's type.
     */
    suspend fun stop(
        agentId: String?,
        agentType: String?,
        text: String,
        atMs: Long,
    ) {
        if (!shows(agentType)) return
        if (agentId == null) {
            val reply = "**$agentType**\n\n$text"
            if (text.isNotBlank()) {
                out(
                    message(SUB_PREFIX + "reply:" + atMs, parentThreadId(), reply, MessageRole.AGENT),
                )
            }
            return
        }
        val sub = byId[agentId] ?: open(agentId, checkNotNull(agentType), null, atMs, announce = false)
        if (text.isNotBlank()) out(message(idOf(sub, "reply"), sub.threadId, text, MessageRole.AGENT))
        finish(sub, "finished")
        sub.reportedStop = true
    }

    /** What the main agent asked [agentId] to do, from a tool result or a list of running tasks. */
    suspend fun describe(
        agentId: String,
        description: String,
    ) {
        if (description.isBlank()) return
        val sub = byId[agentId]
        if (sub == null) {
            descriptions[agentId] = description
            while (descriptions.size > REMEMBERED) descriptions.remove(descriptions.keys.first())
        } else if (sub.description == null) {
            sub.description = description
            out(EventPayload.ThreadUpdated(thread(sub)))
        }
    }

    /** Learns descriptions from a hook event's `background_tasks`, which lists the subagents still running. */
    suspend fun describeFrom(tasks: JsonArray?) {
        val subagentTasks = tasks.orEmpty().mapNotNull { it as? JsonObject }.filter { it.str("type") == SUBAGENT_TASK }
        for (task in subagentTasks) {
            val id = task.str("id") ?: continue
            task.str("description")?.let { describe(id, it) }
        }
    }

    /**
     * Shows every subagent a `Stop` lists as running that the bridge is not showing as working: one that started
     * before this bridge ran or while it was down, or one settled too early. One that reported its own stop stays
     * done: Claude Code lists it as running for a while after it finished. Its thread opens, or opens again, as
     * working, so the session reads as working while it runs.
     */
    suspend fun adoptRunning(
        tasks: JsonArray?,
        atMs: Long,
    ) {
        val running =
            tasks.orEmpty().mapNotNull { it as? JsonObject }.filter {
                it.str("type") == SUBAGENT_TASK && it.str("status") !in FINISHED_TASK
            }
        for (task in running) {
            val id = task.str("id") ?: continue
            val known = byId[id]
            when {
                known == null -> {
                    val type = task.str("agent_type")
                    if (shows(type)) open(id, checkNotNull(type), task.str("description"), atMs, announce = false)
                }

                known.status != AgentState.WORKING && !known.reportedStop -> {
                    reopen(known, atMs)
                }
            }
        }
    }

    /**
     * Takes back a subagent thread an earlier run of the bridge left working, without writing anything, so the
     * session still reads as working after a restart. A later `Stop` that no longer lists it, or its agent
     * ending, settles it.
     */
    fun resume(thread: AgentThread) {
        val agentId = thread.id.removePrefix(THREAD_PREFIX)
        val agentType = thread.title.substringBefore(": ")
        val takes =
            thread.status == AgentState.WORKING &&
                thread.id.startsWith(THREAD_PREFIX) &&
                agentId.isNotEmpty() &&
                agentType.isNotBlank() &&
                !byId.containsKey(agentId)
        if (takes) {
            byId[agentId] =
                Subagent(agentId, thread.id, agentType, descriptionIn(thread, agentType), AgentState.WORKING, null)
        }
    }

    /**
     * Ends every working subagent except those in [keep]: their agent ended, the pane went, or Claude Code
     * reported which subagents still run and these were not among them.
     */
    suspend fun settle(keep: Set<String> = emptySet()) {
        for (sub in byId.values.filter { it.status == AgentState.WORKING && it.agentId !in keep }) {
            finish(sub, "stopped")
        }
    }

    private suspend fun open(
        agentId: String,
        agentType: String,
        description: String?,
        atMs: Long,
        announce: Boolean,
    ): Subagent {
        val threadId = THREAD_PREFIX + agentId
        val known =
            description ?: descriptions.remove(agentId) ?: stored(threadId)?.let { descriptionIn(it, agentType) }
        val sub = Subagent(agentId, threadId, agentType, known, AgentState.WORKING, atMs)
        byId[agentId] = sub
        out(EventPayload.ThreadUpdated(thread(sub)))
        if (announce) out(message(idOf(sub, "start"), parentThreadId(), "${heading(sub)} started."))
        return sub
    }

    private suspend fun reopen(
        sub: Subagent,
        atMs: Long,
    ) {
        sub.reportedStop = false
        sub.status = AgentState.WORKING
        sub.startedAtMs = atMs
        sub.run++
        out(EventPayload.ThreadUpdated(thread(sub)))
    }

    private suspend fun finish(
        sub: Subagent,
        verb: String,
    ) {
        if (sub.status != AgentState.WORKING) return
        sub.status = AgentState.DONE
        sub.startedAtMs = null
        out(EventPayload.ThreadUpdated(thread(sub)))
        out(message(idOf(sub, "end"), parentThreadId(), "${heading(sub)} $verb."))
    }

    private fun thread(sub: Subagent) =
        AgentThread(
            id = sub.threadId,
            sessionId = sessionId,
            parentThreadId = parentThreadId(),
            kind = ThreadKind.SUBAGENT,
            title = titleOf(sub.agentType, sub.description),
            status = sub.status,
        )

    private fun heading(sub: Subagent) = "**${sub.agentType}**" + (sub.description?.let { " ($it)" } ?: "")

    private fun idOf(
        sub: Subagent,
        part: String,
    ) = SUB_PREFIX + sub.agentId + ":" + part + ":" + sub.run

    private fun message(
        id: String,
        threadId: String,
        text: String,
        role: MessageRole = MessageRole.SYSTEM,
    ) = EventPayload.Message(
        id = id,
        threadId = threadId,
        role = role,
        // Agents write CommonMark, as in the ACP adapter.
        content = listOf(ContentBlock.Markdown(text)),
        isStreaming = false,
    )

    companion object {
        /** Every message id the subagents write starts with this. */
        const val SUB_PREFIX = "claude:sub:"
        private const val THREAD_PREFIX = "sub-"
        private const val SUBAGENT_TASK = "subagent"
        private const val REMEMBERED = 50

        /** The thread's title: the subagent's type, then what it was asked to do when that is known. */
        fun titleOf(
            agentType: String,
            description: String?,
        ): String = if (description.isNullOrBlank()) agentType else "$agentType: $description"

        private fun descriptionIn(
            thread: AgentThread,
            agentType: String,
        ): String? = thread.title.removePrefix("$agentType: ").takeIf { it != thread.title && it.isNotBlank() }

        /** The ids of the subagents a hook event's `background_tasks` lists as running, or null when it has none. */
        fun runningIn(tasks: JsonArray?): Set<String>? =
            tasks
                ?.mapNotNull { it as? JsonObject }
                ?.filter { it.str("type") == SUBAGENT_TASK && it.str("status") !in FINISHED_TASK }
                ?.mapNotNull { it.str("id") }
                ?.toSet()

        private val FINISHED_TASK = setOf("completed", "failed", "killed", "stopped")
    }
}
