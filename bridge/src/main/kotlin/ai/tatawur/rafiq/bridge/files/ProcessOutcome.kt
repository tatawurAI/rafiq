package ai.tatawur.rafiq.bridge.files

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/** How a process run by [runCapped] ended. */
internal sealed interface ProcessOutcome {
    /**
     * It exited, or was stopped because it printed more than the cap.
     *
     * @property out what it printed, at most the cap.
     * @property overflowed true when it printed more than the cap and was stopped.
     */
    class Finished(
        val exit: Int,
        val out: ByteArray,
        val err: String,
        val overflowed: Boolean,
    ) : ProcessOutcome

    /** It ran past its time and was killed. */
    data object TimedOut : ProcessOutcome

    /** It could not be started, for example because the program is not installed. */
    data object NotStarted : ProcessOutcome
}

/**
 * The processes one caller started with [runCapped], so that the caller can kill them all when it gives up, for
 * example when the request they serve was dropped. A process started after [killAll] is killed at once.
 */
internal class ProcessGroup {
    private val running = mutableSetOf<Process>()
    private var killed = false

    /** Adds [process], or kills it with its children when the group is already killed. */
    fun add(process: Process) {
        val keep = synchronized(this) { !killed && running.add(process) }
        if (!keep) process.killTree()
    }

    /** Forgets [process], which has ended. */
    fun remove(process: Process) = synchronized(this) { running.remove(process) }

    /** Kills every process of the group with its children, and every one added later. */
    fun killAll() {
        val now =
            synchronized(this) {
                killed = true
                running.toList().also { running.clear() }
            }
        now.forEach { it.killTree() }
    }
}

private fun Process.killTree() {
    descendants().forEach { it.destroyForcibly() }
    destroyForcibly()
}

private val watchdog =
    Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "files-process-watchdog").apply { isDaemon = true }
    }

/**
 * Runs [command] in [directory] with no shell and no input, and returns what it printed. Blocks the caller.
 *
 * Standard output is kept up to [maxOutBytes]. One byte more and the process is killed, so a huge output cannot
 * fill the bridge's memory. A process that outlives [timeout] is killed with its children. Standard error is read
 * at the same time, so neither pipe can fill while the other is waited for, and only its start is kept.
 *
 * @param environment edits the environment the process gets, which starts as the bridge's own.
 * @param group where the process is kept while it runs, so its caller can kill it early.
 */
internal fun runCapped(
    command: List<String>,
    directory: Path,
    maxOutBytes: Int,
    timeout: Duration,
    group: ProcessGroup? = null,
    environment: (MutableMap<String, String>) -> Unit,
): ProcessOutcome {
    val process = start(command, directory, environment) ?: return ProcessOutcome.NotStarted
    group?.add(process)
    process.outputStream.close()
    val timedOut = AtomicBoolean(false)
    val kill = { process.killTree() }
    val timer =
        watchdog.schedule(
            {
                timedOut.set(true)
                kill()
            },
            timeout.inWholeMilliseconds,
            TimeUnit.MILLISECONDS,
        )
    try {
        var err = ByteArray(0)
        val errReader = Thread { err = readCapped(process.errorStream, MAX_ERR_BYTES, drain = true).bytes }
        errReader.isDaemon = true
        errReader.start()
        val out = readCapped(process.inputStream, maxOutBytes)
        if (out.overflowed) kill()
        errReader.join()
        val exit = process.waitFor()
        return if (timedOut.get()) {
            ProcessOutcome.TimedOut
        } else {
            ProcessOutcome.Finished(exit, out.bytes, err.toString(Charsets.UTF_8), out.overflowed)
        }
    } finally {
        timer.cancel(false)
        group?.remove(process)
    }
}

private fun start(
    command: List<String>,
    directory: Path,
    environment: (MutableMap<String, String>) -> Unit,
): Process? =
    try {
        ProcessBuilder(command)
            .directory(directory.toFile())
            .also { environment(it.environment()) }
            .start()
    } catch (_: IOException) {
        null
    }

private class Capped(
    val bytes: ByteArray,
    val overflowed: Boolean,
)

/**
 * Reads [input] until its end or until it has given more than [max] bytes. A closed stream is an end. With [drain]
 * it reads on to the end and drops the rest, so the process never blocks on a full pipe.
 */
private fun readCapped(
    input: InputStream,
    max: Int,
    drain: Boolean = false,
): Capped {
    val kept = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_BYTES)
    var overflowed = false
    try {
        var read = input.read(buffer)
        while (read >= 0) {
            val room = max - kept.size()
            if (room > 0) kept.write(buffer, 0, minOf(read, room))
            overflowed = overflowed || read > room
            read = if (overflowed && !drain) END_OF_STREAM else input.read(buffer)
        }
    } catch (_: IOException) {
        // The process was killed while it was being read: what came before is all there is.
    }
    return Capped(kept.toByteArray(), overflowed)
}

private const val END_OF_STREAM = -1
private const val BUFFER_BYTES = 64 * 1024
private const val MAX_ERR_BYTES = 16 * 1024
