package ai.tatawur.rafiq.bridge.store

import ai.tatawur.rafiq.bridge.sessions.isTmuxSessionId
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.SessionMode
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stored session and the agent's own handle for it, which `AgentAdapter.resume` needs.
 *
 * @property terminalAllowed the `terminal_allowed` of the session's newest `session_updated`, so a tmux session's
 *   Terminal answer is announced again only when it changes, across restarts too. Null when the log has none to go
 *   by.
 */
data class StoredSession(
    val session: Session,
    val agentSessionRef: String,
    val terminalAllowed: Boolean? = null,
)

/**
 * One event as the log stores it, with its payload still the JSON text that was written, for a reader that wants to
 * measure or decode it away from the database thread.
 *
 * @property payloadJson the payload's JSON, as `protocolJson` encoded it when the event was appended.
 */
class StoredEvent(
    val sessionId: String,
    val seq: Long,
    val timestampMs: Long,
    val payloadJson: String,
) {
    /** The event, decoded. */
    fun decode(): Event =
        Event(sessionId, seq, timestampMs, protocolJson.decodeFromString(EventPayload.serializer(), payloadJson))
}

/**
 * The bridge's SQLite store: sessions, threads and the append-only event log.
 *
 * Every event is stored with a `seq` that the log assigns, in the same transaction as the insert, so
 * `seq` is gapless and increases by one per session. The session and thread tables are projections
 * of the events, updated in that same transaction, so the lists the app shows never disagree with
 * the log.
 *
 * Everything runs on [dispatcher] over one connection, one task at a time. That is what makes
 * concurrent appends safe, and it is also the ordering [subscribe] relies on, so the dispatcher
 * must not run tasks in parallel.
 *
 * @param jdbcUrl the SQLite JDBC URL. Use [open] to build one from a data folder.
 * @param dispatcher runs all database work, one task at a time. Tests may pass their own.
 */
@Suppress("MagicNumber", "TooManyFunctions") // JDBC addresses columns by position; one class owns the one connection.
class EventLog(
    jdbcUrl: String,
    private val dispatcher: CoroutineDispatcher,
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    private val connection: Connection = DriverManager.getConnection(jdbcUrl)
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>>()
    private val allSubscribers = CopyOnWriteArrayList<Subscription>()

    init {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA journal_mode = WAL")
            // With WAL, NORMAL can lose the last few commits in a power cut but never corrupts the log,
            // and it saves an fsync on every event.
            statement.execute("PRAGMA synchronous = NORMAL")
            (SCHEMA + SummaryProjection.schema).forEach(statement::execute)
        }
        migrate()
    }

    /**
     * Brings a database written by an older bridge up to date. `user_version` counts the steps
     * applied: step 1 added the summary tables, which are rebuilt from the events once. Step 2 added each
     * session's permission modes, which older sessions do not have. Step 3 added the Terminal answer of each session's
     * newest `session_updated`, read once from the events.
     */
    private fun migrate() {
        val version =
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA user_version").use { rows -> if (rows.next()) rows.getInt(1) else 0 }
            }
        if (version >= SCHEMA_VERSION) return
        transaction {
            if (version < 1) SummaryProjection.rebuild(connection)
            addMissingSessionColumns()
            if (version < 3) backfillTerminalAllowed()
            connection.createStatement().use { it.execute("PRAGMA user_version = $SCHEMA_VERSION") }
        }
    }

    /** A table made by an older bridge lacks the newer columns. A new one already has them from [SCHEMA]. */
    private fun addMissingSessionColumns() {
        val existing =
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(sessions)").use { rows -> rows.collect { it.getString(2) } }
            }
        val added =
            mapOf(
                "permission_mode" to "TEXT",
                "available_modes" to "TEXT NOT NULL DEFAULT '[]'",
                "terminal_allowed" to "INTEGER",
            ).filterKeys { it !in existing }
        connection.createStatement().use { statement ->
            added.forEach { (column, type) -> statement.execute("ALTER TABLE sessions ADD COLUMN $column $type") }
        }
    }

    /**
     * Copies `terminal_allowed` from each session's newest `session_updated` into its row. The field's default is
     * true, so an event from before the field existed counts as true.
     */
    private fun backfillTerminalAllowed() {
        connection.createStatement().use {
            it.execute(
                "UPDATE sessions SET terminal_allowed = (SELECT COALESCE(json_extract(payload, " +
                    "'$.session.terminal_allowed'), 1) FROM events WHERE events.session_id = sessions.id AND " +
                    "payload LIKE '{\"type\":\"session_updated\",%' ORDER BY seq DESC LIMIT 1) " +
                    "WHERE terminal_allowed IS NULL",
            )
        }
    }

    /**
     * Creates a session with its first two events, [EventPayload.SessionUpdated] and
     * [EventPayload.ThreadUpdated] for its main thread, in one transaction, so a session never exists
     * without its main thread.
     */
    suspend fun createSession(
        session: Session,
        agentSessionRef: String,
        mainThread: AgentThread,
    ) {
        onDispatcher {
            val events =
                transaction {
                    connection
                        .prepareStatement(
                            "INSERT INTO sessions(id, agent, project_path, title, status, agent_session_ref, " +
                                "created_at_ms, updated_at_ms, permission_mode, available_modes, terminal_allowed, " +
                                "last_seq) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)",
                        ).use {
                            it.setString(1, session.id)
                            it.setString(2, session.agent)
                            it.setString(3, session.projectPath)
                            it.setString(4, session.title)
                            it.setString(5, wireName(session.status))
                            it.setString(6, agentSessionRef)
                            it.setLong(7, session.createdAtMs)
                            it.setLong(8, session.updatedAtMs)
                            it.setString(9, session.permissionMode)
                            it.setString(10, encodeModes(session.availableModes))
                            it.setBoolean(11, session.terminalAllowed)
                            it.executeUpdate()
                        }
                    listOf(
                        insertEvent(session.id, EventPayload.SessionUpdated(session)),
                        insertEvent(session.id, EventPayload.ThreadUpdated(mainThread)),
                    )
                }
            events.forEach(::publish)
        }
    }

    /**
     * Logs a [EventPayload.SessionUpdated] with [change] applied to the stored session, reading and writing in
     * one transaction, so a status that changes in between is never overwritten with an old one. Logs nothing
     * when [change] leaves the session as it was.
     *
     * @return the event logged, or null when nothing changed or there is no such session.
     */
    suspend fun updateSession(
        sessionId: String,
        change: (Session) -> Session,
    ): Event? =
        onDispatcher {
            val event =
                transaction {
                    val stored =
                        connection.prepareStatement("SELECT $SESSION_COLUMNS FROM sessions WHERE id = ?").use {
                            it.setString(1, sessionId)
                            it.executeQuery().use { rows -> rows.collect(::readSession).firstOrNull() }
                        }
                    val before = stored?.session
                    val after = before?.let(change)
                    if (before == null || after == null || after == before) {
                        null
                    } else {
                        insertEvent(sessionId, EventPayload.SessionUpdated(after.copy(updatedAtMs = clock.millis())))
                    }
                }
            event?.also(::publish)
        }

    /** Changes which agent a session shows as, for a tmux session where an agent started or stopped later. */
    suspend fun updateAgent(
        sessionId: String,
        agent: String,
    ) {
        onDispatcher {
            transaction {
                connection.prepareStatement("UPDATE sessions SET agent = ? WHERE id = ?").use {
                    it.setString(1, agent)
                    it.setString(2, sessionId)
                    it.executeUpdate()
                }
            }
        }
    }

    /** Changes a session's project folder, for a tmux session whose agent started in another folder later. */
    suspend fun updateProject(
        sessionId: String,
        projectPath: String,
    ) {
        onDispatcher {
            transaction {
                connection.prepareStatement("UPDATE sessions SET project_path = ? WHERE id = ?").use {
                    it.setString(1, projectPath)
                    it.setString(2, sessionId)
                    it.executeUpdate()
                }
            }
        }
    }

    /** Records the handle the agent gave a resumed session, which can differ from the one it had before. */
    suspend fun updateAgentSessionRef(
        sessionId: String,
        agentSessionRef: String,
    ) {
        onDispatcher {
            transaction {
                connection.prepareStatement("UPDATE sessions SET agent_session_ref = ? WHERE id = ?").use {
                    it.setString(1, agentSessionRef)
                    it.setString(2, sessionId)
                    it.executeUpdate()
                }
            }
        }
    }

    /**
     * Appends [payload] to the session's log and applies it to the session and thread tables, in one
     * transaction. Live subscribers see the event before the next append starts, so they see events in
     * `seq` order.
     *
     * @throws IllegalArgumentException when the session does not exist.
     */
    suspend fun append(
        sessionId: String,
        payload: EventPayload,
    ): Event =
        onDispatcher {
            val event = transaction { insertEvent(sessionId, payload) }
            publish(event)
            event
        }

    /**
     * Returns up to [limit] events of the session with `seq` greater than [afterSeq], in `seq` order. The payloads
     * are decoded on the caller's thread, not the database's.
     */
    suspend fun after(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<Event> = storedAfter(sessionId, afterSeq, limit).map(StoredEvent::decode)

    /** [after], with each payload left as its stored JSON, so the database thread decodes nothing. */
    suspend fun storedAfter(
        sessionId: String,
        afterSeq: Long,
        limit: Int,
    ): List<StoredEvent> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT session_id, seq, ts_ms, payload FROM events WHERE session_id = ? AND seq > ? " +
                        "ORDER BY seq LIMIT ?",
                ).use {
                    it.setString(1, sessionId)
                    it.setLong(2, afterSeq)
                    it.setInt(3, limit)
                    it.executeQuery().use { rows ->
                        rows.collect { row ->
                            StoredEvent(row.getString(1), row.getLong(2), row.getLong(3), row.getString(4))
                        }
                    }
                }
        }

    /** The session's newest [limit] events, oldest first. */
    suspend fun latest(
        sessionId: String,
        limit: Int,
    ): List<Event> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT session_id, seq, ts_ms, payload FROM events WHERE session_id = ? ORDER BY seq DESC LIMIT ?",
                ).use {
                    it.setString(1, sessionId)
                    it.setInt(2, limit)
                    it.executeQuery().use { rows -> rows.collect(::readEvent) }.reversed()
                }
        }

    /**
     * Starts delivering the session's new events to the returned [Subscription]. Events appended before
     * this call are not delivered, so a caller that wants history reads [after] once subscribed, and
     * drops delivered events it has already read.
     *
     * @param capacity how many events may wait unread before the subscription is closed as too slow.
     */
    suspend fun subscribe(
        sessionId: String,
        capacity: Int,
    ): Subscription =
        onDispatcher {
            val subscription =
                Subscription(Channel(capacity)) { closed ->
                    subscribers.computeIfPresent(sessionId) { _, list ->
                        list.remove(closed)
                        list.takeIf { it.isNotEmpty() }
                    }
                }
            subscribers.computeIfAbsent(sessionId) { CopyOnWriteArrayList() }.add(subscription)
            subscription
        }

    /**
     * Like [subscribe], but for every session's new events, including sessions created later. The push notifier
     * uses it. Same bounded buffer: a reader that falls behind is closed.
     */
    suspend fun subscribeAll(capacity: Int): Subscription =
        onDispatcher {
            Subscription(Channel(capacity)) { closed -> allSubscribers.remove(closed) }.also(allSubscribers::add)
        }

    /** The ids of the session's approval requests that have no [EventPayload.ApprovalResolved] in its log. */
    suspend fun unresolvedApprovals(sessionId: String): List<String> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT json_extract(payload, '\$.id') FROM events WHERE session_id = ? " +
                        "AND json_extract(payload, '\$.type') = 'approval_request' " +
                        "AND json_extract(payload, '\$.id') NOT IN (SELECT json_extract(payload, '\$.id') " +
                        "FROM events WHERE session_id = ? " +
                        "AND json_extract(payload, '\$.type') = 'approval_resolved') " +
                        "ORDER BY seq",
                ).use {
                    it.setString(1, sessionId)
                    it.setString(2, sessionId)
                    it.executeQuery().use { rows -> rows.collect { row -> row.getString(1) } }
                }
        }

    /**
     * Every `preview_available` with no `preview_ended` for its id, as session id to preview id, oldest first. A
     * restart ends these, since the proxies that served them are gone.
     */
    suspend fun openPreviews(): List<Pair<String, String>> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT session_id, json_extract(payload, '\$.id') FROM events " +
                        "WHERE json_extract(payload, '\$.type') = 'preview_available' " +
                        "AND json_extract(payload, '\$.id') NOT IN (SELECT json_extract(payload, '\$.id') " +
                        "FROM events WHERE json_extract(payload, '\$.type') = 'preview_ended') " +
                        "ORDER BY ts_ms, seq",
                ).use {
                    it.executeQuery().use { rows -> rows.collect { row -> row.getString(1) to row.getString(2) } }
                }
        }

    /**
     * Every session whose last `session_ports_changed` lists a port, oldest first. A restart clears these, since the
     * bridge sends a list again only when it changes, and the ports may be gone.
     */
    suspend fun sessionsWithOpenPorts(): List<String> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT e.session_id FROM events e " +
                        "WHERE json_extract(e.payload, '\$.type') = 'session_ports_changed' " +
                        "AND json_array_length(e.payload, '\$.ports') > 0 " +
                        "AND e.seq = (SELECT MAX(l.seq) FROM events l WHERE l.session_id = e.session_id " +
                        "AND json_extract(l.payload, '\$.type') = 'session_ports_changed') " +
                        "ORDER BY e.ts_ms, e.seq",
                ).use {
                    it.executeQuery().use { rows -> rows.collect { row -> row.getString(1) } }
                }
        }

    /**
     * Every `auth_required` with no `auth_resolved` for its id, as session id to sign-in id, oldest first. A restart
     * ends these, since sign-in flows live in memory only.
     */
    suspend fun openSignIns(): List<Pair<String, String>> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT session_id, json_extract(payload, '\$.id') FROM events " +
                        "WHERE json_extract(payload, '\$.type') = 'auth_required' " +
                        "AND json_extract(payload, '\$.id') NOT IN (SELECT json_extract(payload, '\$.id') " +
                        "FROM events WHERE json_extract(payload, '\$.type') = 'auth_resolved') " +
                        "ORDER BY ts_ms, seq",
                ).use {
                    it.executeQuery().use { rows -> rows.collect { row -> row.getString(1) to row.getString(2) } }
                }
        }

    /** The session and its agent handle, or null when no such session exists. */
    suspend fun session(sessionId: String): StoredSession? =
        onDispatcher {
            connection.prepareStatement("SELECT $SESSION_COLUMNS FROM sessions WHERE id = ?").use {
                it.setString(1, sessionId)
                it.executeQuery().use { rows -> rows.collect(::readSession).firstOrNull() }
            }
        }

    /** Every session, most recently updated first. */
    suspend fun sessions(): List<Session> =
        onDispatcher {
            connection.createStatement().use {
                it
                    .executeQuery("SELECT $SESSION_COLUMNS FROM sessions ORDER BY updated_at_ms DESC, id")
                    .use { rows -> rows.collect(::readSession).map(StoredSession::session) }
            }
        }

    /**
     * Every session with its newest `seq`, preview line and open approvals, most recently updated
     * first. Reads the summary tables kept by [SummaryProjection], never the events.
     */
    suspend fun summaries(): List<SessionSummary> =
        onDispatcher {
            val previews = SummaryProjection.previews(connection)
            val approvals = SummaryProjection.openApprovals(connection)
            connection.createStatement().use { statement ->
                statement
                    .executeQuery("SELECT $SESSION_COLUMNS, last_seq FROM sessions ORDER BY updated_at_ms DESC, id")
                    .use { rows ->
                        rows.collect { row ->
                            val session = readSession(row).session
                            SessionSummary(
                                session = session,
                                lastSeq = row.getLong(12),
                                lastLine = previews[session.id],
                                openApprovals = approvals[session.id].orEmpty(),
                            )
                        }
                    }
            }
        }

    /**
     * True when the session's log holds a message or a tool call on [threadId], that is, the thread has chat. Matched
     * on the stored JSON, whose `type` field comes first. Quotes inside a string value are escaped, so message text
     * cannot fake the `thread_id` match. The session filter uses the primary key, newest first, and the search stops
     * at the first match. A thread with no chat reads all of the session's events, so callers ask once per thread.
     */
    suspend fun hasChat(
        sessionId: String,
        threadId: String,
    ): Boolean =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT 1 FROM events WHERE session_id = ? AND " +
                        "(payload LIKE '{\"type\":\"message\",%' OR payload LIKE '{\"type\":\"tool_call\",%') " +
                        "AND payload LIKE ? ESCAPE '\\' ORDER BY seq DESC LIMIT 1",
                ).use {
                    val field = "\"thread_id\":" + JsonPrimitive(threadId)
                    it.setString(1, sessionId)
                    it.setString(2, "%" + field.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
                    it.executeQuery().use { rows -> rows.next() }
                }
        }

    /** The session's threads, oldest first. */
    suspend fun threads(sessionId: String): List<AgentThread> =
        onDispatcher {
            connection
                .prepareStatement(
                    "SELECT id, session_id, parent_thread_id, kind, title, status FROM threads " +
                        "WHERE session_id = ? ORDER BY rowid",
                ).use {
                    it.setString(1, sessionId)
                    it.executeQuery().use { rows -> rows.collect(::readThread) }
                }
        }

    override fun close() {
        subscribers.values.flatten().forEach(Subscription::close)
        allSubscribers.forEach(Subscription::close)
        connection.close()
    }

    private suspend fun <T> onDispatcher(block: () -> T): T = withContext(dispatcher) { block() }

    @Suppress("TooGenericExceptionCaught") // Rolled back and rethrown, never swallowed.
    private fun <T> transaction(block: () -> T): T {
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (failure: Throwable) {
            connection.rollback()
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    private fun insertEvent(
        sessionId: String,
        payload: EventPayload,
    ): Event {
        val now = clock.millis()
        val seq =
            connection.prepareStatement("SELECT last_seq FROM sessions WHERE id = ?").use {
                it.setString(1, sessionId)
                it.executeQuery().use { rows ->
                    require(rows.next()) { "No session with id '$sessionId'." }
                    rows.getLong(1) + 1
                }
            }
        connection.prepareStatement("UPDATE sessions SET last_seq = ?, updated_at_ms = ? WHERE id = ?").use {
            it.setLong(1, seq)
            it.setLong(2, now)
            it.setString(3, sessionId)
            it.executeUpdate()
        }
        connection.prepareStatement("INSERT INTO events(session_id, seq, ts_ms, payload) VALUES (?, ?, ?, ?)").use {
            it.setString(1, sessionId)
            it.setLong(2, seq)
            it.setLong(3, now)
            it.setString(4, protocolJson.encodeToString(EventPayload.serializer(), payload))
            it.executeUpdate()
        }
        project(sessionId, payload)
        SummaryProjection.apply(connection, sessionId, seq, payload)
        return Event(sessionId = sessionId, seq = seq, timestampMs = now, payload = payload)
    }

    /** Keeps the session and thread tables in step with the event just stored. */
    private fun project(
        sessionId: String,
        payload: EventPayload,
    ) {
        when (payload) {
            is EventPayload.SessionUpdated -> setSessionFields(sessionId, payload.session)
            is EventPayload.ThreadUpdated -> upsertThread(sessionId, payload.thread)
            is EventPayload.StatusChanged -> setStatus(sessionId, payload.threadId, payload.state)
            else -> Unit
        }
    }

    private fun setSessionFields(
        sessionId: String,
        session: Session,
    ) {
        connection
            .prepareStatement(
                "UPDATE sessions SET title = ?, status = ?, permission_mode = ?, available_modes = ?, " +
                    "terminal_allowed = ? WHERE id = ?",
            ).use {
                it.setString(1, session.title)
                it.setString(2, wireName(session.status))
                it.setString(3, session.permissionMode)
                it.setString(4, encodeModes(session.availableModes))
                it.setBoolean(5, session.terminalAllowed)
                it.setString(6, sessionId)
                it.executeUpdate()
            }
    }

    private fun setStatus(
        sessionId: String,
        threadId: String?,
        state: AgentState,
    ) {
        val sql =
            if (threadId == null) {
                "UPDATE sessions SET status = ? WHERE id = ?"
            } else {
                "UPDATE threads SET status = ? WHERE session_id = ? AND id = ?"
            }
        connection.prepareStatement(sql).use {
            it.setString(1, wireName(state))
            it.setString(2, sessionId)
            if (threadId != null) it.setString(3, threadId)
            it.executeUpdate()
        }
        if (threadId != null) mirrorMainThreadStatus(sessionId, threadId, state)
    }

    /** The session's status is its main thread's status, because real agents report thread-level status only. */
    private fun mirrorMainThreadStatus(
        sessionId: String,
        threadId: String,
        state: AgentState,
    ) {
        connection
            .prepareStatement(
                "UPDATE sessions SET status = ? WHERE id = ? AND EXISTS " +
                    "(SELECT 1 FROM threads WHERE session_id = ? AND id = ? AND kind = ?)",
            ).use {
                it.setString(1, wireName(state))
                it.setString(2, sessionId)
                it.setString(3, sessionId)
                it.setString(4, threadId)
                it.setString(5, wireName(ThreadKind.MAIN))
                it.executeUpdate()
            }
    }

    private fun upsertThread(
        sessionId: String,
        thread: AgentThread,
    ) {
        connection
            .prepareStatement(
                "INSERT INTO threads(session_id, id, parent_thread_id, kind, title, status) " +
                    "VALUES (?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(session_id, id) DO UPDATE SET parent_thread_id = excluded.parent_thread_id, " +
                    "kind = excluded.kind, title = excluded.title, status = excluded.status",
            ).use {
                it.setString(1, sessionId)
                it.setString(2, thread.id)
                it.setString(3, thread.parentThreadId)
                it.setString(4, wireName(thread.kind))
                it.setString(5, thread.title)
                it.setString(6, wireName(thread.status))
                it.executeUpdate()
            }
        mirrorMainThreadStatus(sessionId, thread.id, thread.status)
    }

    /** Hands [event] to each subscriber without ever waiting: one that has no room is closed as too slow. */
    private fun publish(event: Event) {
        subscribers[event.sessionId]?.forEach { it.offer(event) }
        allSubscribers.forEach { it.offer(event) }
    }

    private fun readEvent(rows: ResultSet): Event =
        Event(
            sessionId = rows.getString(1),
            seq = rows.getLong(2),
            timestampMs = rows.getLong(3),
            payload = protocolJson.decodeFromString(EventPayload.serializer(), rows.getString(4)),
        )

    private fun readSession(rows: ResultSet): StoredSession =
        StoredSession(
            session =
                Session(
                    id = rows.getString(1),
                    agent = rows.getString(2),
                    projectPath = rows.getString(3),
                    title = rows.getString(4),
                    status = fromWireName(rows.getString(5)),
                    createdAtMs = rows.getLong(7),
                    updatedAtMs = rows.getLong(8),
                    terminal = isTmuxSessionId(rows.getString(1)),
                    permissionMode = rows.getString(9),
                    availableModes = decodeModes(rows.getString(10)),
                ),
            agentSessionRef = rows.getString(6),
            terminalAllowed = rows.getBoolean(11).takeUnless { rows.wasNull() },
        )

    private fun readThread(rows: ResultSet): AgentThread =
        AgentThread(
            id = rows.getString(1),
            sessionId = rows.getString(2),
            parentThreadId = rows.getString(3),
            kind = fromWireName<ThreadKind>(rows.getString(4)),
            title = rows.getString(5),
            status = fromWireName(rows.getString(6)),
        )

    companion object {
        /** The schema steps this build applies, see [migrate]. */
        private const val SCHEMA_VERSION = 3

        private const val SESSION_COLUMNS =
            "id, agent, project_path, title, status, agent_session_ref, created_at_ms, updated_at_ms, " +
                "permission_mode, available_modes, terminal_allowed"

        private val SCHEMA =
            listOf(
                """CREATE TABLE IF NOT EXISTS sessions (
                    id TEXT PRIMARY KEY,
                    agent TEXT NOT NULL,
                    project_path TEXT NOT NULL,
                    title TEXT NOT NULL,
                    status TEXT NOT NULL,
                    agent_session_ref TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    last_seq INTEGER NOT NULL,
                    permission_mode TEXT,
                    available_modes TEXT NOT NULL DEFAULT '[]',
                    terminal_allowed INTEGER
                )""",
                """CREATE TABLE IF NOT EXISTS threads (
                    session_id TEXT NOT NULL REFERENCES sessions(id),
                    id TEXT NOT NULL,
                    parent_thread_id TEXT,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    status TEXT NOT NULL,
                    PRIMARY KEY (session_id, id)
                )""",
                """CREATE TABLE IF NOT EXISTS events (
                    session_id TEXT NOT NULL REFERENCES sessions(id),
                    seq INTEGER NOT NULL,
                    ts_ms INTEGER NOT NULL,
                    payload TEXT NOT NULL,
                    PRIMARY KEY (session_id, seq)
                ) WITHOUT ROWID""",
            )

        /**
         * Opens the log in [dataDir], creating the folder and the `rafiq.db` file if needed. With no
         * folder it opens an in-memory database that is gone when the bridge stops.
         */
        fun open(
            dataDir: Path?,
            dispatcher: CoroutineDispatcher,
            clock: Clock = Clock.systemUTC(),
        ): EventLog {
            val url =
                if (dataDir == null) {
                    "jdbc:sqlite::memory:"
                } else {
                    val file = dataDir.resolve("rafiq.db")
                    createPrivate(dataDir, file)
                    "jdbc:sqlite:$file"
                }
            return EventLog(url, dispatcher, clock)
        }
    }
}

/**
 * Makes [dir] readable by this user only and creates [file] the same way. SQLite gives its `-wal` and
 * `-shm` files the database's mode.
 */
private fun createPrivate(
    dir: Path,
    file: Path,
) {
    if ("posix" !in dir.fileSystem.supportedFileAttributeViews()) {
        Files.createDirectories(dir)
        return
    }
    val folderMode = PosixFilePermissions.fromString("rwx------")
    val fileMode = PosixFilePermissions.fromString("rw-------")
    if (!Files.isDirectory(dir)) Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(folderMode))
    Files.setPosixFilePermissions(dir, folderMode)
    if (!Files.exists(file)) Files.createFile(file, PosixFilePermissions.asFileAttribute(fileMode))
    Files.setPosixFilePermissions(file, fileMode)
}

private fun <T> ResultSet.collect(read: (ResultSet) -> T): List<T> {
    val rows = mutableListOf<T>()
    while (next()) rows += read(this)
    return rows
}

private val modesSerializer = ListSerializer(SessionMode.serializer())

private fun encodeModes(modes: List<SessionMode>): String = protocolJson.encodeToString(modesSerializer, modes)

private fun decodeModes(raw: String?): List<SessionMode> =
    raw?.let { protocolJson.decodeFromString(modesSerializer, it) }.orEmpty()

/** The wire name of an enum value, so stored text never depends on the Kotlin constant's name. */
private inline fun <reified T : Enum<T>> wireName(value: T): String = protocolJson.encodeToString(value).trim('"')

private inline fun <reified T : Enum<T>> fromWireName(name: String): T = protocolJson.decodeFromString("\"$name\"")
