package ai.tatawur.rafiq.bridge.tmux

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** tmux could not be run, or it failed in a way that is not "no server is running". */
class TmuxException(
    message: String,
) : Exception(message)

/** One tmux session, by the id tmux gave it and the name you gave it. */
data class TmuxSession(
    val id: String,
    val name: String,
    /** How many clients are attached to it right now. */
    val attached: Int = 0,
    /** When tmux started it, in seconds since the Unix epoch, or 0 when tmux did not say. */
    val createdAtS: Long = 0,
    /** The pid of the tmux server that holds it, or 0 when tmux did not say. A new server starts its ids again. */
    val serverPid: Long = 0,
)

/** One pane of a tmux session. */
data class PaneInfo(
    val sessionName: String,
    val paneId: String,
    val panePid: Int,
    val path: String,
    /** True for the pane the session shows by default: the active pane of its active window. */
    val isCurrent: Boolean,
)

/**
 * The tmux server the bridge talks to: the default server, or the one named by [socket] (`tmux -L`).
 *
 * Every tmux process the bridge starts goes through here, so the socket choice is made in one place. The
 * `TMUX` variable is removed from their environment. It would otherwise point tmux at the server the bridge
 * itself happens to run inside, whatever [socket] says.
 *
 * Every one runs with `-u`, so tmux writes UTF-8 whatever the locale. Without a UTF-8 locale, which a service
 * started by launchd or systemd often lacks, tmux writes the tab between format fields as `_`, and every
 * character outside ASCII in a session or window name as `_`, so nothing the bridge reads back would parse.
 *
 * @param binary the tmux program. Tests point it at a script to see which commands run.
 */
class TmuxServer(
    val socket: String? = null,
    private val binary: String = "tmux",
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The command line for tmux with [args], socket and `-u` included. */
    fun commandLine(vararg args: String): List<String> =
        listOf(binary, "-u") + (socket?.let { listOf("-L", it) } ?: emptyList()) + args

    /** Starts a tmux process that stays open, such as a control-mode client. */
    fun start(vararg args: String): Process =
        ProcessBuilder(commandLine(*args))
            .redirectErrorStream(true)
            .also(::cleanEnvironment)
            .start()

    /** The tmux version as (major, minor), or null when tmux is missing or prints something unexpected. */
    suspend fun version(): Pair<Int, Int>? {
        val text = run("-V")?.takeIf { it.exit == 0 }?.out ?: return null
        return VERSION.find(text)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
    }

    /**
     * Every session on the server. Empty when there is no server running, which is what a server with no
     * sessions left looks like.
     *
     * @throws TmuxException when tmux cannot be run or fails for another reason.
     */
    suspend fun sessions(): List<TmuxSession> =
        // The name comes last, so nothing it holds can shift the fields before it.
        listing(
            "list-sessions",
            "-F",
            "#{session_id}\t#{session_attached}\t#{session_created}\t#{pid}\t#{session_name}",
        ).mapNotNull { line ->
            val parts = line.split('\t', limit = SESSION_FIELDS)
            if (parts.size == SESSION_FIELDS && parts[0].startsWith("$")) {
                TmuxSession(
                    id = parts[0],
                    name = parts[SESSION_NAME],
                    attached = parts[ATTACHED].toIntOrNull() ?: 0,
                    createdAtS = parts[CREATED].toLongOrNull() ?: 0,
                    serverPid = parts[SERVER_PID].toLongOrNull() ?: 0,
                )
            } else {
                null
            }
        }

    /** The session whose name is exactly [name]. A name that merely starts with it does not count. */
    suspend fun session(name: String): TmuxSession? = sessions().firstOrNull { it.name == name }

    /** Every pane of every session. Empty when there is no server running. @throws TmuxException as [sessions]. */
    suspend fun panes(): List<PaneInfo> =
        listing(
            "list-panes",
            "-a",
            "-F",
            "#{session_name}\t#{pane_id}\t#{pane_pid}\t#{window_active}\t#{pane_active}\t#{pane_current_path}",
        ).mapNotNull { line ->
            val parts = line.split('\t', limit = PANE_FIELDS)
            val pid = parts.getOrNull(PID)?.toIntOrNull()
            if (parts.size == PANE_FIELDS && pid != null) {
                PaneInfo(parts[0], parts[1], pid, parts[PATH], parts[WINDOW_ACTIVE] == "1" && parts[PANE_ACTIVE] == "1")
            } else {
                null
            }
        }

    /**
     * Ends the view sessions an earlier bridge left behind. A leftover has a name this bridge gives its views
     * (`rafiq-view-` and an id) and no client attached. A view another bridge is using has a client, and a
     * session of your own with a similar name does not match the pattern, so neither is touched. Only this
     * server is looked at.
     */
    suspend fun killLeftoverViews() {
        for (session in sessions().filter { it.attached == 0 && LEFTOVER_VIEW.matches(it.name) }) {
            run("kill-session", "-t", session.id)
        }
    }

    /**
     * Read-only scrollback of the active pane of window [window] of session [name], or of the session's current
     * window when [window] is null: up to [lines] lines of history above the screen, then the screen, with
     * colours. Only `display-message` and `capture-pane` run, so nothing about the window, its size or what a
     * client sees changes. Null when there is no such session or window.
     */
    suspend fun history(
        name: String,
        window: Int?,
        lines: Int,
    ): History? {
        val target = "=$name:" + (window?.toString() ?: "")
        val meta = run("display-message", "-p", "-t", target, "#{alternate_on} #{pane_width}")
        val fields =
            meta
                ?.takeIf { it.exit == 0 }
                ?.out
                ?.trim()
                ?.split(' ') ?: return null
        val capture = run("capture-pane", "-p", "-e", "-S", "-$lines", "-t", target)?.takeIf { it.exit == 0 }
        return capture?.let {
            History(it.out.removeSuffix("\n"), fields[0] == "1", fields.getOrNull(1)?.toIntOrNull() ?: 0)
        }
    }

    /** What [history] read: the lines joined with `\n`, whether the pane is on the alternate screen, its width. */
    class History(
        val text: String,
        val alternateScreen: Boolean,
        val cols: Int,
    )

    /** Runs one tmux command. Null when the program could not be started or was killed for hanging. */
    private suspend fun run(vararg args: String): ProcessResult? =
        withContext(io) { runCapturing(commandLine(*args), EXEC_TIMEOUT_SECONDS) }

    private suspend fun listing(vararg args: String): List<String> {
        val result = run(*args) ?: throw TmuxException("tmux could not be run.")
        if (result.exit != 0) {
            if (noServer(result.err)) return emptyList()
            throw TmuxException("tmux ${args.first()} failed: ${result.err.trim()}")
        }
        return result.out.lines().filter(String::isNotBlank)
    }

    companion object {
        /** Name prefix of the sessions the bridge makes to view a pane. Never listed, never opened. */
        const val VIEW_PREFIX = "rafiq-view-"

        /** The oldest tmux the terminal view works with, for `pause-after`. */
        val MINIMUM_VERSION = 3 to 2

        /** True when [version], as major and minor, is at least [MINIMUM_VERSION]. */
        fun isSupported(version: Pair<Int, Int>): Boolean =
            version.first > MINIMUM_VERSION.first ||
                (version.first == MINIMUM_VERSION.first && version.second >= MINIMUM_VERSION.second)

        /** `rafiq-view-<process nonce>-<id>`, or the older `rafiq-view-<id>`. */
        private val LEFTOVER_VIEW = Regex("rafiq-view-([0-9a-f]{6}-)?[0-9a-f]{8}")

        private const val EXEC_TIMEOUT_SECONDS = 5L
        private const val PANE_FIELDS = 6
        private const val SESSION_FIELDS = 5
        private const val ATTACHED = 1
        private const val CREATED = 2
        private const val SERVER_PID = 3
        private const val SESSION_NAME = 4
        private const val PID = 2
        private const val WINDOW_ACTIVE = 3
        private const val PANE_ACTIVE = 4
        private const val PATH = 5
        private val VERSION = Regex("(\\d+)\\.(\\d+)")

        /**
         * Whether [err] says no server is running on the socket: none was started, or its last session ended, which
         * removes the socket. tmux says "error connecting to <socket> (<reason>)" for that too, and for a socket that
         * is there but could not be used for a moment. Only a missing socket counts, judged by the file and not by the
         * reason, which the system may translate. Anything else is an error, so a passing hiccup does not read as
         * every session gone.
         */
        private fun noServer(err: String): Boolean =
            "no server running" in err ||
                CONNECT_ERROR
                    .find(err)
                    ?.groupValues
                    ?.get(1)
                    ?.let { socket -> !Files.exists(Path.of(socket)) } == true

        private val CONNECT_ERROR = Regex("error connecting to (.+) \\(")
    }
}
