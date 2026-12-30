package ai.tatawur.rafiq.bridge.tmux

import ai.tatawur.rafiq.bridge.FakeAdapter
import ai.tatawur.rafiq.bridge.server.TestClock
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The tmux session source against a real tmux on a throwaway socket. */
@Timeout(120)
class TmuxSessionSourceTest {
    @TempDir
    lateinit var dir: Path

    private val tmux = TestTmux()
    private val bridges = mutableListOf<RealBridge>()

    @AfterEach
    fun cleanUp() {
        bridges.forEach(RealBridge::close)
        tmux.close()
    }

    private fun open(
        vararg allowed: String,
        enabled: Boolean = true,
        agents: AgentDetector = AgentDetector(claudeCommand = "rafiq-no-such-claude"),
    ): RealBridge {
        val settings = TerminalSettings(enabled, allowed.toSet(), tmux.socket)
        return RealBridge(dir.resolve("data"), TerminalGate(settings, tmux.server), agents = agents).also(bridges::add)
    }

    private fun RealBridge.listed(): List<String> =
        Regex("\"id\":\"(tmux-[^\"]+)\"")
            .findAll(get("/sessions").body())
            .map { it.groupValues[1] }
            .toList()
            .sorted()

    private fun RealBridge.post(path: String) = post(path, """{"text":"hello"}""")

    private fun RealBridge.refresh() = runBlocking { tmuxSource!!.refresh() }

    @Test
    fun an_allowed_session_is_listed_as_a_terminal_session_and_a_killed_one_leaves_on_the_next_poll() {
        tmux.newSession("weather-app")
        tmux.newSession("docs-site")
        tmux.newSession("scratch")
        tmux.newSession("rafiq-view-1")
        val bridge = open("weather-app", "docs-site", "rafiq-view-1")
        assertEquals(emptyList(), bridge.listed(), "nothing is shown before the first poll")

        bridge.refresh()

        // The view session is on the allow-list by name and is still never shown. scratch is not allowed.
        assertEquals(listOf("tmux-docs-site", "tmux-weather-app"), bridge.listed())
        val body = bridge.get("/sessions").body()
        assertTrue("\"terminal\":true" in body && "\"agent\":\"terminal\"" in body, body)

        tmux.tmux("kill-session", "-t", "=weather-app")
        bridge.refresh()
        assertEquals(listOf("tmux-docs-site"), bridge.listed())

        // The last session going takes the tmux server with it, which is a normal answer and not a failure.
        tmux.tmux("kill-session", "-t", "=docs-site")
        tmux.tmux("kill-session", "-t", "=scratch")
        tmux.tmux("kill-session", "-t", "=rafiq-view-1")
        bridge.refresh()
        assertEquals(emptyList(), bridge.listed())
    }

    private val scopes = mutableListOf<CoroutineScope>()

    /** A scope for a started source's polls, cancelled after the test. */
    private fun pollScope() = CoroutineScope(Dispatchers.Default).also(scopes::add)

    @AfterEach
    fun stopPolls() = scopes.forEach(CoroutineScope::cancel)

    @Test
    fun a_session_killed_while_the_bridge_was_down_is_not_shown_as_waiting_after_it_restarts() {
        tmux.newSession("weather-app")
        tmux.newSession("docs-site")
        val first = open("weather-app", "docs-site")
        first.refresh()
        runBlocking {
            first.fixture.log.append(
                "tmux-weather-app",
                EventPayload.StatusChanged("main", AgentState.WAITING_ON_YOU, null),
            )
        }
        assertEquals(
            AgentState.WAITING_ON_YOU,
            runBlocking {
                first.fixture.log
                    .session("tmux-weather-app")!!
                    .session.status
            },
        )
        first.close()
        bridges.remove(first)
        tmux.tmux("kill-session", "-t", "=weather-app")

        val restarted = open("weather-app", "docs-site")
        runBlocking { restarted.tmuxSource!!.start(pollScope()) }

        // Started before the server answers: the live session is there at once, the dead one never is.
        assertTrue(restarted.tmuxSource!!.isVisible("tmux-docs-site"), "start returned before the first poll")
        assertEquals(listOf("tmux-docs-site"), restarted.listed(), "listed as the bridge starts")
        restarted.refresh()
        assertEquals(listOf("tmux-docs-site"), restarted.listed())
        val settled =
            runBlocking {
                restarted.fixture.log
                    .session("tmux-weather-app")!!
                    .session.status
            }
        assertEquals(AgentState.DONE, settled, "the log no longer says waiting")
        assertEquals(
            AgentState.DONE,
            runBlocking {
                restarted.fixture.log
                    .threads("tmux-weather-app")
                    .single()
                    .status
            },
        )
    }

    @Test
    fun a_tmux_session_without_a_reader_refuses_a_chat_prompt_and_starts_no_agent() {
        tmux.newSession("weather-app")
        // An agent named like the session's own, so an unguarded prompt would start it through the adapter.
        val adapter = FakeAdapter("terminal")
        val settings = TerminalSettings(true, setOf("weather-app"), tmux.socket)
        val bridge =
            RealBridge(
                dir.resolve("data"),
                TerminalGate(settings, tmux.server),
                adapter = adapter,
            ).also(bridges::add)
        bridge.refresh()

        val answer = bridge.post("/sessions/tmux-weather-app/prompt")

        assertEquals(409, answer.statusCode())
        assertTrue("chat_unavailable" in answer.body(), answer.body())
        assertTrue(adapter.started.isEmpty(), "an agent was started for a tmux session")
    }

    @Test
    fun the_agent_list_is_asked_once_for_a_while_and_a_hung_one_does_not_hold_the_poll() {
        val bin = Files.createDirectory(dir.resolve("bin"))
        Files.createSymbolicLink(bin.resolve("claude"), Path.of("/bin/sleep"))
        tmux.newSession("weather-app", "${bin.resolve("claude")} 1000")
        val panePid = tmux.tmux("display-message", "-p", "-t", "=weather-app:", "#{pane_pid}").trim().toInt()
        val table = runBlocking { AgentDetector.processTable() }
        assumeTrue(AgentDetector.claudeProcessesUnder(panePid, table).isNotEmpty(), "no process named claude here")
        val panes = runBlocking { tmux.server.panes() }
        val counter = dir.resolve("asked.txt")
        val counting = bin.resolve("claude-counting")
        Files.writeString(counting, "#!/bin/sh\necho x >> '$counter'\necho '[{\"pid\": $panePid, \"cwd\": \"/w\"}]'\n")
        counting.toFile().setExecutable(true)
        var now = 1_000_000L
        val detector = AgentDetector(claudeCommand = counting.toString(), nowMs = { now })

        runBlocking {
            detector.detect(panes, table)
            now += 3_000
            detector.detect(panes, table)
        }
        assertEquals(1, Files.readAllLines(counter).size, "asked again within the cache time")
        now += 30_000
        runBlocking { detector.detect(panes, table) }
        assertEquals(2, Files.readAllLines(counter).size, "never asked again after the cache time")

        // A list command that hangs is given up on, and the process tree decides.
        val hanging = bin.resolve("claude-hanging")
        Files.writeString(hanging, "#!/bin/sh\nexec sleep 300\n")
        hanging.toFile().setExecutable(true)
        val hung = AgentDetector(claudeCommand = hanging.toString(), timeoutSeconds = 1)
        val found = runBlocking { hung.detect(panes, table) }
        assertEquals("claude-code", found.getValue("weather-app").agent)
    }

    @Test
    fun a_session_listed_as_a_shell_takes_claudes_folder_once_claude_runs_in_it() {
        val home = Files.createDirectory(dir.resolve("home"))
        val project = Files.createDirectory(dir.resolve("weather-app")).toRealPath()
        tmux.tmux("new-session", "-d", "-s", "weather-app", "-c", home.toString(), "-x", "120", "-y", "40", "cat")
        val bin = Files.createDirectory(dir.resolve("bin"))
        Files.createSymbolicLink(bin.resolve("claude"), Path.of("/bin/sleep"))
        val pidFile = dir.resolve("claude.pid")
        val list = bin.resolve("claude-list")
        Files.writeString(
            list,
            "#!/bin/sh\nprintf '[{\"pid\": %s, \"cwd\": \"%s\"}]' \"\$(cat '$pidFile')\" '$project'\n",
        )
        list.toFile().setExecutable(true)
        val bridge = open("weather-app", agents = AgentDetector(claudeCommand = list.toString()))
        bridge.tmuxSource!!.permissionModeOf = { "plan" }
        bridge.refresh()
        val stored = {
            runBlocking {
                bridge.fixture.log
                    .session("tmux-weather-app")!!
                    .session
            }
        }
        assertEquals(home.toRealPath().toString(), Path.of(stored().projectPath).toRealPath().toString())

        tmux.tmux("respawn-pane", "-k", "-t", "=weather-app:", "${bin.resolve("claude")} 1000")
        val panePid = tmux.tmux("display-message", "-p", "-t", "=weather-app:", "#{pane_pid}").trim()
        Files.writeString(pidFile, panePid)
        val table = runBlocking { AgentDetector.processTable() }
        assumeTrue(AgentDetector.claudeProcessesUnder(panePid.toInt(), table).isNotEmpty(), "no process named claude")
        bridge.refresh()

        assertEquals("claude-code", stored().agent)
        assertEquals(project.toString(), stored().projectPath)
        // The update keeps the fields the log does not store: the permission mode and the Terminal flag.
        val update =
            runBlocking { bridge.fixture.log.latest("tmux-weather-app", 20) }
                .mapNotNull { it.payload as? EventPayload.SessionUpdated }
                .last()
                .session
        assertEquals("plan", update.permissionMode)
        assertEquals(bridge.tmuxSource!!.present(stored()).terminalAllowed, update.terminalAllowed)
    }

    /** A tmux that lists `weather-app` and fails every call while [failing] exists. */
    private fun failingTmux(failing: Path): TmuxServer {
        val tmuxStandIn = dir.resolve("tmux")
        Files.writeString(
            tmuxStandIn,
            "#!/bin/sh\n[ -e '$failing' ] && { echo boom >&2; exit 1; }\n[ \"$1\" = -u ] && shift\n" +
                "case \"$1\" in\n" +
                "  list-sessions) printf '\$1\\t0\\t1767225600\\t4242\\tweather-app\\n' ;;\n" +
                "  list-panes) printf 'weather-app\\t%%1\\t999999\\t1\\t1\\t/tmp\\n' ;;\n" +
                "esac\n",
        )
        tmuxStandIn.toFile().setExecutable(true)
        return TmuxServer(binary = tmuxStandIn.toString())
    }

    @Test
    fun a_failed_poll_keeps_the_list_once_and_a_second_failure_in_a_row_hides_it() {
        val failing = dir.resolve("tmux-fails")
        val gate = TerminalGate(TerminalSettings(true, setOf("weather-app")), failingTmux(failing))
        val log = EventLog.open(null, Dispatchers.IO.limitedParallelism(1))
        val source = TmuxSessionSource(gate, log, AgentDetector(claudeCommand = "rafiq-no-such-claude"))
        val id = "tmux-weather-app"
        try {
            runBlocking { source.poll() }
            assertTrue(source.isVisible(id))

            Files.createFile(failing)
            runBlocking { source.poll() }
            assertTrue(source.isVisible(id), "one failed poll hid the session")
            runBlocking { source.poll() }
            assertFalse(source.isVisible(id), "a tmux that keeps failing left the session listed")

            Files.delete(failing)
            runBlocking { source.poll() }
            assertTrue(source.isVisible(id))
            // A good poll starts the count again.
            Files.createFile(failing)
            runBlocking { source.poll() }
            assertTrue(source.isVisible(id), "a failure after a good poll hid the session")
        } finally {
            log.close()
        }
    }

    @Test
    fun a_tmux_that_hangs_holds_the_start_for_the_first_poll_limit_only_and_the_polls_go_on() =
        runTest {
            val hanging = dir.resolve("tmux-hangs")
            val hung = dir.resolve("tmux-hung")
            Files.createFile(hanging)
            val standIn = dir.resolve("tmux")
            Files.writeString(
                standIn,
                "#!/bin/sh\n[ -e '$hanging' ] && { touch '$hung'; exec sleep 300; }\n[ \"$1\" = -u ] && shift\n" +
                    "case \"$1\" in\n" +
                    "  list-sessions) printf '\$1\\t0\\t1767225600\\t4242\\tweather-app\\n' ;;\n" +
                    "esac\n",
            )
            standIn.toFile().setExecutable(true)
            val gate =
                TerminalGate(TerminalSettings(true, setOf("weather-app")), TmuxServer(binary = standIn.toString()))
            val log = EventLog.open(null, Dispatchers.IO.limitedParallelism(1))
            val source = TmuxSessionSource(gate, log, AgentDetector(claudeCommand = "rafiq-no-such-claude"))
            try {
                source.start(backgroundScope, firstPollLimit = 5.seconds)

                assertEquals(5_000, testScheduler.currentTime, "the start did not wait out the limit")
                assertFalse(source.isVisible("tmux-weather-app"))

                // Once tmux answers again, a later poll lists the session.
                withContext(Dispatchers.Default) {
                    withTimeout(60.seconds) {
                        while (!Files.exists(hung)) delay(50)
                        Files.delete(hanging)
                        while (!source.isVisible("tmux-weather-app")) delay(50)
                    }
                }
            } finally {
                log.close()
            }
        }

    @Test
    fun a_failed_poll_after_a_good_one_keeps_which_sessions_terminal_may_open() {
        val failing = dir.resolve("tmux-fails")
        val settings =
            TerminalSettings(true, setOf("weather-app"), terminal = true, shellSessions = setOf("weather-app"))
        val gate = TerminalGate(settings, failingTmux(failing))
        val log = EventLog.open(null, Dispatchers.IO.limitedParallelism(1))
        val source = TmuxSessionSource(gate, log, AgentDetector(claudeCommand = "rafiq-no-such-claude"))
        try {
            runBlocking { source.poll() }
            assertTrue(gate.canOpen("weather-app"), "the good poll opens the session")

            Files.createFile(failing)
            runBlocking { source.poll() }

            assertTrue(gate.canOpen("weather-app"), "one failed poll took Terminal away")
        } finally {
            log.close()
        }
    }

    @Test
    fun with_terminal_off_a_tmux_session_in_the_log_is_not_listed_even_when_tmux_has_it() {
        tmux.newSession("weather-app")
        val on = open("weather-app")
        on.refresh()
        on.close()
        bridges.remove(on)

        val off = open("weather-app", enabled = false)
        off.refresh()

        assertEquals(emptyList(), off.listed())
    }

    @Test
    fun a_claude_process_under_the_pane_makes_the_session_claude_code_when_the_agent_list_agrees() {
        val bin = Files.createDirectory(dir.resolve("bin"))
        val claude = bin.resolve("claude")
        // The process list names a program by the name it was started under, so a link to sleep is a "claude".
        Files.createSymbolicLink(claude, Path.of("/bin/sleep"))
        tmux.newSession("weather-app", "$claude 1000")
        val panePid = tmux.tmux("display-message", "-p", "-t", "=weather-app:", "#{pane_pid}").trim().toInt()
        val table = runBlocking { AgentDetector.processTable() }
        assumeTrue(
            AgentDetector.claudeProcessesUnder(panePid, table).isNotEmpty(),
            "this system does not report the copied program under the name claude",
        )
        val listed = bin.resolve("claude-agents-listed")
        Files.writeString(listed, "#!/bin/sh\necho '[{\"pid\": $panePid, \"cwd\": \"/work/weather-app\"}]'\n")
        listed.toFile().setExecutable(true)
        val empty = bin.resolve("claude-agents-empty")
        Files.writeString(empty, "#!/bin/sh\necho '[]'\n")
        empty.toFile().setExecutable(true)

        val agreeing = open("weather-app", agents = AgentDetector(claudeCommand = listed.toString()))
        agreeing.refresh()
        val body = agreeing.get("/sessions").body()
        assertTrue("\"agent\":\"claude-code\"" in body && "/work/weather-app" in body, body)

        // A claude process the agent list does not know is not a live session.
        val sessions = runBlocking { tmux.server.panes() }
        val detected =
            runBlocking { AgentDetector(claudeCommand = empty.toString()).detect(sessions, table) }
        assertEquals("terminal", detected.getValue("weather-app").agent)
        assertFalse(detected.isEmpty())
    }

    private val clock = TestClock()

    private fun source(
        log: EventLog,
        vararg allowed: String,
        server: TmuxServer = tmux.server,
    ) = TmuxSessionSource(
        TerminalGate(TerminalSettings(true, allowed.toSet(), tmux.socket), server),
        log,
        AgentDetector(claudeCommand = "rafiq-no-such-claude"),
        clock,
    )

    private fun memoryLog() = EventLog("jdbc:sqlite::memory:", Dispatchers.IO, clock)

    private fun EventLog.newestFirst() = runBlocking { summaries().map { it.session.id } }

    private fun EventLog.stored(id: String) = runBlocking { checkNotNull(session(id)).session }

    private fun EventLog.threadStates(id: String) = runBlocking { threads(id).map { it.status } }

    /** Marks the session and its main thread as waiting on you, as a hook would. */
    private fun EventLog.waiting(id: String) =
        runBlocking {
            append(id, EventPayload.StatusChanged(null, AgentState.WAITING_ON_YOU, null))
            append(id, EventPayload.StatusChanged("main", AgentState.WAITING_ON_YOU, null))
        }

    private fun TmuxSessionSource.scan() = runBlocking { refresh() }

    @Test
    fun a_session_killed_and_started_again_between_two_polls_moves_to_the_top_and_starts_done() {
        memoryLog().use { log ->
            val source = source(log, "weather-app", "docs-site")
            // The reader is told after the reset is in the log, so what it writes again lands on top of it.
            val toldReader = mutableListOf<Pair<String, AgentState>>()
            source.onRecreated = { name -> toldReader += name to log.stored("tmux-$name").status }
            tmux.newSession("weather-app")
            tmux.newSession("docs-site")
            source.scan()
            // Both were first seen at the same time, so the list falls back to the id.
            assertEquals(listOf("tmux-docs-site", "tmux-weather-app"), log.newestFirst())
            clock.advance(1.minutes)
            log.waiting("tmux-weather-app")
            log.waiting("tmux-docs-site")
            clock.advance(1.minutes)

            tmux.tmux("kill-session", "-t", "=weather-app")
            tmux.newSession("weather-app")
            source.scan()

            assertEquals(listOf("tmux-weather-app", "tmux-docs-site"), log.newestFirst())
            val started = log.stored("tmux-weather-app")
            assertEquals(clock.millis(), started.updatedAtMs)
            assertEquals(AgentState.DONE, started.status)
            assertEquals(listOf(AgentState.DONE), log.threadStates("tmux-weather-app"))
            assertEquals(AgentState.WAITING_ON_YOU, log.stored("tmux-docs-site").status, "docs-site was not touched")

            clock.advance(1.minutes)
            source.scan()
            assertEquals(started.updatedAtMs, log.stored("tmux-weather-app").updatedAtMs, "a quiet poll moved it")
            assertEquals(listOf("weather-app" to AgentState.DONE), toldReader)
        }
    }

    @Test
    fun a_session_started_again_while_the_bridge_was_down_is_new_after_the_restart_and_one_left_alone_is_not() {
        memoryLog().use { log ->
            tmux.newSession("weather-app")
            tmux.newSession("docs-site")
            source(log, "weather-app", "docs-site").scan()
            log.waiting("tmux-weather-app")
            log.waiting("tmux-docs-site")

            tmux.tmux("kill-session", "-t", "=weather-app")
            tmux.newSession("weather-app")
            clock.advance(1.minutes)
            source(log, "weather-app", "docs-site").scan()

            assertEquals(AgentState.DONE, log.stored("tmux-weather-app").status)
            assertEquals(listOf(AgentState.DONE), log.threadStates("tmux-weather-app"))
            assertEquals(AgentState.WAITING_ON_YOU, log.stored("tmux-docs-site").status)
            assertEquals(listOf(AgentState.WAITING_ON_YOU), log.threadStates("tmux-docs-site"))
        }
    }

    @Test
    fun leaving_the_allow_list_and_coming_back_is_not_a_new_session() {
        memoryLog().use { log ->
            tmux.newSession("weather-app")
            tmux.newSession("docs-site")
            source(log, "weather-app", "docs-site").scan()
            log.waiting("tmux-weather-app")

            source(log, "docs-site").scan()
            source(log, "weather-app", "docs-site").scan()

            assertEquals(AgentState.WAITING_ON_YOU, log.stored("tmux-weather-app").status)
            assertEquals(listOf(AgentState.WAITING_ON_YOU), log.threadStates("tmux-weather-app"))
        }
    }

    @Test
    fun a_moment_when_tmux_cannot_be_reached_does_not_make_every_session_new() {
        val unreachable = dir.resolve("unreachable")
        val standIn = dir.resolve("tmux")
        // tmux itself, except that while the flag file exists it cannot use a socket that is there.
        Files.writeString(
            standIn,
            "#!/bin/sh\n[ -e '$unreachable' ] && " +
                "{ echo 'error connecting to $dir (Resource temporarily unavailable)' >&2; exit 1; }\n" +
                "exec tmux \"\$@\"\n",
        )
        standIn.toFile().setExecutable(true)
        memoryLog().use { log ->
            val source = source(log, "weather-app", server = TmuxServer(tmux.socket, binary = standIn.toString()))
            tmux.newSession("weather-app")
            source.scan()
            log.waiting("tmux-weather-app")
            val before = log.stored("tmux-weather-app")

            Files.createFile(unreachable)
            clock.advance(1.minutes)
            runBlocking { source.poll() }
            Files.delete(unreachable)
            clock.advance(1.minutes)
            source.scan()

            val after = log.stored("tmux-weather-app")
            assertEquals(before.updatedAtMs, after.updatedAtMs)
            assertEquals(AgentState.WAITING_ON_YOU, after.status)
        }
    }

    /** Each session's place in the list and its newest seq, which the app compares to see what changed. */
    private fun EventLog.listState() =
        runBlocking { summaries().associate { it.session.id to (it.session.updatedAtMs to it.lastSeq) } }

    @Test
    fun a_restart_with_the_same_settings_writes_nothing_and_settings_changed_meanwhile_are_announced() {
        memoryLog().use { log ->
            tmux.newSession("weather-app")
            tmux.newSession("docs-site")
            source(log, "weather-app", "docs-site").scan()
            val before = log.listState()

            clock.advance(1.minutes)
            source(log, "weather-app", "docs-site").scan()

            assertEquals(before, log.listState(), "a restart moved a session or wrote to its log")

            // While the bridge was down, Terminal was turned on for the shell in weather-app.
            clock.advance(1.minutes)
            val settings =
                TerminalSettings(
                    true,
                    setOf("weather-app", "docs-site"),
                    tmux.socket,
                    terminal = true,
                    shellSessions = setOf("weather-app"),
                )
            TmuxSessionSource(
                TerminalGate(settings, tmux.server),
                log,
                AgentDetector(claudeCommand = "rafiq-no-such-claude"),
                clock,
            ).scan()

            val after = log.listState()
            assertEquals(clock.millis() to before.getValue("tmux-weather-app").second + 1, after["tmux-weather-app"])
            assertEquals(before["tmux-docs-site"], after["tmux-docs-site"])
            val announced = runBlocking { log.latest("tmux-weather-app", 1) }.single().payload
            assertEquals(true, (announced as EventPayload.SessionUpdated).session.terminalAllowed)
        }
    }

    @Test
    fun a_session_started_again_with_claude_in_it_starts_done_whatever_the_old_one_left() {
        val bin = Files.createDirectory(dir.resolve("bin"))
        // The process list names a program by the name it was started under, so a link to sleep is a "claude".
        val claude = bin.resolve("claude")
        Files.createSymbolicLink(claude, Path.of("/bin/sleep"))
        memoryLog().use { log ->
            val names = listOf("weather-app", "docs-site")
            val source = source(log, *names.toTypedArray())
            names.forEach { tmux.newSession(it, "$claude 1000") }
            val panePid = tmux.tmux("display-message", "-p", "-t", "=weather-app:", "#{pane_pid}").trim().toInt()
            assumeTrue(
                AgentDetector.claudeProcessesUnder(panePid, runBlocking { AgentDetector.processTable() }).isNotEmpty(),
                "this system does not report the linked program under the name claude",
            )
            source.scan()
            // The old sessions' readers left one mid-turn with a subagent at work, and the other failed.
            runBlocking {
                log.append("tmux-weather-app", EventPayload.StatusChanged("main", AgentState.WORKING, null))
                log.append(
                    "tmux-weather-app",
                    EventPayload.ThreadUpdated(
                        AgentThread(
                            "sub-1",
                            "tmux-weather-app",
                            "main",
                            ThreadKind.SUBAGENT,
                            "Explore",
                            AgentState.WORKING,
                        ),
                    ),
                )
                log.append("tmux-docs-site", EventPayload.StatusChanged("main", AgentState.ERROR, null))
            }

            names.forEach {
                tmux.tmux("kill-session", "-t", "=$it")
                tmux.newSession(it, "$claude 1000")
            }
            clock.advance(1.minutes)
            source.scan()

            // A new conversation's start writes no status, so the session starts as one listed for the first time
            // does, and the reader takes over from the next hook.
            for (id in listOf("tmux-weather-app", "tmux-docs-site")) {
                assertEquals(AgentState.DONE, log.stored(id).status, id)
                assertEquals(clock.millis(), log.stored(id).updatedAtMs, id)
            }
            val threads = runBlocking { log.threads("tmux-weather-app") }.associate { it.id to it.status }
            assertEquals(mapOf("main" to AgentState.DONE, "sub-1" to AgentState.DONE), threads)
            assertEquals(listOf(AgentState.DONE), log.threadStates("tmux-docs-site"))
        }
    }

    @Test
    fun a_session_from_before_the_upgrade_that_has_ended_is_new_when_its_name_comes_back() {
        memoryLog().use { log ->
            val id = "tmux-weather-app"
            // It ended in an error, which the bridge does not settle when a session goes, so only a recreate resets it.
            runBlocking {
                log.createSession(
                    Session(id, "terminal", "/", "weather-app", AgentState.ERROR, 0, 0, terminal = true),
                    "tmux",
                    AgentThread("main", id, null, ThreadKind.MAIN, "weather-app", AgentState.ERROR),
                )
            }
            tmux.newSession("docs-site")
            val source = source(log, "weather-app", "docs-site")
            source.scan()

            tmux.newSession("weather-app")
            clock.advance(1.minutes)
            source.scan()

            assertEquals(AgentState.DONE, log.stored(id).status)
            assertEquals(listOf(AgentState.DONE), log.threadStates(id))
        }
    }
}
