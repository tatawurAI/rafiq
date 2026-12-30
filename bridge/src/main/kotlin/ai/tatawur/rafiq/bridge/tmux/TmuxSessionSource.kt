package ai.tatawur.rafiq.bridge.tmux

import ai.tatawur.rafiq.bridge.sessions.TMUX_SESSION_PREFIX
import ai.tatawur.rafiq.bridge.sessions.isTmuxSessionId
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.store.StoredSession
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Clock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Shows the allowed tmux sessions as sessions of the bridge, in the same log and lists as sessions you start
 * from the app. Id `tmux-<name>`, agent `claude-code` or `terminal`, `terminal = true`.
 *
 * A session is visible only while the gate allows its name and tmux still has it. Both are checked on every
 * poll, so a session that is killed leaves the list on the next one. [start] waits a few seconds at most for the
 * first poll, so the bridge can serve the sessions tmux has from its first request. Until a poll has worked nothing is visible,
 * and a session in the log whose tmux session is gone never is. When tmux cannot be asked, the last good list stays
 * for one more poll, and then nothing is visible. A tmux session that is gone is also settled in the log:
 * if it was shown as working or waiting on you, it becomes done, so no later reader of the log sees a stale
 * "Waiting on you".
 *
 * The log keeps the tmux session each id was last seen as: tmux's own session id, its server's pid and the
 * second it was created.
 * When a name turns up as a different tmux session, it was killed and started again, while the bridge watched or
 * while it was down. The id stays `tmux-<name>` (ADR 0013), but the session is marked as updated now, so it moves
 * to the top of the list as a new one would, and it starts out done, like a session listed for the first time.
 * A scan that sees the same tmux session again changes nothing, whatever the allow-list, a failed scan or a restart
 * of the bridge did in between: whether Terminal may open it is announced only when it differs from the stored one.
 */
class TmuxSessionSource(
    private val gate: TerminalGate,
    private val log: EventLog,
    private val agents: AgentDetector = AgentDetector(),
    private val clock: Clock = Clock.systemUTC(),
    private val interval: Duration = 3.seconds,
) {
    private val scan = Mutex()

    @Volatile
    private var visible: Set<String> = emptySet()

    /** Polls in a row that failed, so a passing hiccup keeps the list and a lasting one empties it. */
    @Volatile
    private var failedPolls = 0

    /**
     * Called after every scan with the panes of the allowed sessions and the process table it used, so the Claude
     * reader can follow the agent panes without asking tmux again. Set once, before [start].
     */
    @Volatile
    var onScan: (suspend (panes: List<PaneInfo>, processes: Map<Int, Pair<Int, String>>) -> Unit)? = null

    /**
     * Called after [onScan] with each tmux session this scan found started again, once its reset is in the log, so
     * the Claude reader writes again what a hook in the new session told it before the reset. Set once, before
     * [start].
     */
    @Volatile
    var onRecreated: (suspend (tmuxSessionName: String) -> Unit)? = null

    /**
     * The agent's permission mode per session, from the Claude reader. Like `terminalAllowed`, it is not stored
     * in the log, so every session this source shows or announces carries it. Set once, before [start].
     */
    @Volatile
    var permissionModeOf: (sessionId: String) -> String? = { null }

    /** Sessions [forgetLegacyRef] has looked at. */
    private val legacyChecked = mutableSetOf<String>()

    /** Whether clients may see the session: not a tmux session, or one this source lists right now. */
    fun isVisible(sessionId: String): Boolean = !isTmuxSessionId(sessionId) || sessionId in visible

    /**
     * [session] with `terminalAllowed` as of the last scan. The log's row keeps only the answer last announced, so a
     * scan can tell a change. The value served is always the gate's, because it follows the bridge's settings and
     * the agent in the pane, not the session's history.
     */
    fun present(session: Session): Session =
        if (isTmuxSessionId(session.id)) {
            withExtras(session, gate.canOpen(session.id.removePrefix(TMUX_SESSION_PREFIX)))
        } else {
            session
        }

    /**
     * [session] with the fields the log does not store: `terminal`, [terminalAllowed] and the permission mode.
     * Every `SessionUpdated` for a tmux session is built through here, so none of them resets one of these.
     */
    private fun withExtras(
        session: Session,
        terminalAllowed: Boolean,
    ): Session =
        session.copy(
            terminal = true,
            terminalAllowed = terminalAllowed,
            permissionMode = permissionModeOf(session.id) ?: session.permissionMode,
        )

    /**
     * Polls every interval until [scope] ends, and returns once the first poll is done or [firstPollLimit] has
     * passed. Main calls it before the server binds, so a phone that asks right after a restart finds its tmux
     * sessions instead of a 404. A first poll that takes longer goes on in [scope], and the bridge serves meanwhile
     * with nothing listed yet.
     */
    suspend fun start(
        scope: CoroutineScope,
        firstPollLimit: Duration = FIRST_POLL_LIMIT,
    ) {
        val firstPoll = CompletableDeferred<Unit>()
        scope.launch {
            while (true) {
                poll()
                firstPoll.complete(Unit)
                delay(interval)
            }
        }
        if (withTimeoutOrNull(firstPollLimit) { firstPoll.await() } == null) {
            logger.warn("The first tmux scan took longer than {}, so the bridge starts without it.", firstPollLimit)
        }
    }

    /**
     * One poll. A failed one keeps the list of the last good poll once, so one slow `tmux` call does not answer
     * 404 for every session, and a second failure in a row hides them until a poll works again. Which sessions
     * Terminal may open is kept through any number of failures, so a phone that has Terminal open keeps it.
     */
    @Suppress("TooGenericExceptionCaught") // A failed poll is retried on the next turn.
    suspend fun poll() {
        try {
            refresh()
            failedPolls = 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (++failedPolls > KEPT_FAILED_POLLS) visible = emptySet()
            logger.warn("tmux poll failed: {}", failure.toString())
        }
    }

    /** Looks at tmux once: lists new sessions, updates agents, and settles the ones that are gone. */
    suspend fun refresh() =
        scan.withLock {
            val settings = gate.settings
            if (!settings.enabled) return@withLock
            val existing = gate.server.sessions()
            val allowed = existing.filter { settings.allows(it.name) }
            val names = allowed.map { it.name }.toSet()
            val panes = if (allowed.isEmpty()) emptyList() else gate.server.panes().filter { it.sessionName in names }
            val processes = if (panes.isEmpty()) emptyMap() else AgentDetector.processTable()
            val detected = if (panes.isEmpty()) emptyMap() else agents.detect(panes, processes)
            val opens = mutableSetOf<String>()
            val recreated = mutableListOf<String>()
            for (session in allowed) {
                val found = detected[session.name] ?: DetectedAgent(AgentDetector.TERMINAL, null)
                val terminalAllowed = settings.access(session.name, found.agent != AgentDetector.TERMINAL).terminal
                if (terminalAllowed) opens += session.name
                if (show(session, found, terminalAllowed)) recreated += session.name
            }
            settleGone(existing.map { it.name }.toSet())
            visible = names.map { TMUX_SESSION_PREFIX + it }.toSet()
            gate.updateOpenable(opens)
            onScan?.invoke(panes, processes)
            recreated.forEach { onRecreated?.invoke(it) }
        }

    /** Lists or updates one tmux session. True when it was started again under a name the log already had. */
    private suspend fun show(
        tmuxSession: TmuxSession,
        found: DetectedAgent,
        terminalAllowed: Boolean,
    ): Boolean {
        val name = tmuxSession.name
        val id = TMUX_SESSION_PREFIX + name
        val ref = sessionRef(tmuxSession)
        val stored = log.session(id)
        val recreated = stored != null && showAgain(stored, ref, found, terminalAllowed)
        if (stored == null) {
            val now = clock.millis()
            val session =
                Session(
                    id = id,
                    agent = found.agent,
                    projectPath = found.projectPath ?: "/",
                    title = name,
                    status = AgentState.DONE,
                    createdAtMs = now,
                    updatedAtMs = now,
                    terminal = true,
                    terminalAllowed = terminalAllowed,
                )
            val main = AgentThread(MAIN_THREAD, id, null, ThreadKind.MAIN, name, AgentState.DONE)
            log.createSession(session, ref, main)
        }
        return recreated
    }

    /**
     * [show] for a session the log already has: a changed agent or folder, a recreate, or a new Terminal answer.
     * True for a recreate.
     */
    private suspend fun showAgain(
        stored: StoredSession,
        ref: String,
        found: DetectedAgent,
        terminalAllowed: Boolean,
    ): Boolean {
        val id = stored.session.id
        // A session first listed as a shell somewhere else gets Claude's folder once Claude runs in it, so the
        // hooks and the record are looked for in the right project.
        val project =
            found.projectPath?.takeIf { found.agent == AgentDetector.CLAUDE_CODE } ?: stored.session.projectPath
        val changed = stored.session.agent != found.agent || stored.session.projectPath != project
        // A row from before the log kept the tmux session has nothing to compare with: it is taken as this one.
        val recreated = stored.agentSessionRef != ref && stored.agentSessionRef != LEGACY_SESSION_REF
        // A new session starts done, Claude or not: a new conversation's start writes no status, so whatever is
        // stored is the old session's, and the reader takes over from the next hook.
        if (recreated) log.settleThreads(id)
        // Any event moves the stored update time to now, and with it the session to the top of the list. So the
        // Terminal answer is compared with the stored one, not with what this process said: a restart with the same
        // settings writes nothing, and settings changed while the bridge was down are announced.
        if (changed || recreated || stored.terminalAllowed != terminalAllowed) {
            if (stored.session.agent != found.agent) log.updateAgent(id, found.agent)
            if (stored.session.projectPath != project) log.updateProject(id, project)
            val current = if (recreated) log.session(id)?.session ?: stored.session else stored.session
            val fresh = if (recreated) current.copy(status = AgentState.DONE, updatedAtMs = clock.millis()) else current
            val updated = withExtras(fresh.copy(agent = found.agent, projectPath = project), terminalAllowed)
            log.append(id, EventPayload.SessionUpdated(updated))
        }
        // Written last, so a recreate cut short by a crash is found again on the next scan.
        if (stored.agentSessionRef != ref) log.updateAgentSessionRef(id, ref)
        return recreated
    }

    /** A tmux session tmux no longer has cannot be working or waiting on anything. */
    private suspend fun settleGone(existingNames: Set<String>) {
        val gone =
            log.sessions().filter {
                isTmuxSessionId(
                    it.id,
                ) && it.id.removePrefix(TMUX_SESSION_PREFIX) !in existingNames
            }
        for (session in gone) {
            forgetLegacyRef(session.id)
            if (session.status.isRunning()) {
                log.append(session.id, EventPayload.StatusChanged(null, AgentState.DONE, ENDED_DETAIL))
            }
            for (thread in log.threads(session.id).filter { it.status.isRunning() }) {
                log.append(session.id, EventPayload.StatusChanged(thread.id, AgentState.DONE, ENDED_DETAIL))
            }
        }
    }

    /**
     * A row from before the log kept the tmux session is taken as the running one when tmux lists it. Once tmux no
     * longer has it, it is marked as gone, so the session that later takes its name is seen as new. Each id is
     * looked at once per process.
     */
    private suspend fun forgetLegacyRef(sessionId: String) {
        if (!legacyChecked.add(sessionId)) return
        if (log.session(sessionId)?.agentSessionRef ==
            LEGACY_SESSION_REF
        ) {
            log.updateAgentSessionRef(sessionId, GONE_REF)
        }
    }

    private companion object {
        const val MAIN_THREAD = "main"
        const val LEGACY_SESSION_REF = "tmux"
        const val GONE_REF = "tmux:gone"

        /** How long the bridge waits for the first poll before it serves. */
        val FIRST_POLL_LIMIT = 5.seconds

        /** Failed polls in a row that still keep the last good list. */
        const val KEPT_FAILED_POLLS = 1

        /**
         * Names one tmux session for as long as it lives: tmux's id is unique while its server runs, a new server
         * has a new pid, and the second it was created tells apart two servers that happen to share a pid.
         */
        fun sessionRef(session: TmuxSession): String = "tmux:${session.serverPid}:${session.id}:${session.createdAtS}"

        const val ENDED_DETAIL = "The tmux session ended."
        val logger = LoggerFactory.getLogger(TmuxSessionSource::class.java)
    }
}

private fun AgentState.isRunning() = this == AgentState.WORKING || this == AgentState.WAITING_ON_YOU

/**
 * A new tmux session under an old name starts with nothing running: every thread the old one left working,
 * waiting or failed is done, as the main thread of a session listed for the first time is.
 */
private suspend fun EventLog.settleThreads(sessionId: String) {
    for (thread in threads(sessionId).filter { it.status != AgentState.DONE }) {
        append(sessionId, EventPayload.StatusChanged(thread.id, AgentState.DONE, null))
    }
}
