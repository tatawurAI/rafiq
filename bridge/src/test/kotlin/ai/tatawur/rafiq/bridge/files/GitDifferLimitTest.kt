package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** At most three diffs run at once, and a dropped request leaves no git behind. */
@Timeout(60)
class GitDifferLimitTest {
    @TempDir
    lateinit var dir: Path

    /**
     * A git that passes the start-up checks, then, for any real call, starts a child that sleeps, records the child's
     * pid in [started], and waits for it, as a git busy with a huge repository would.
     */
    private fun slowGit(started: Path): Path {
        val script = dir.resolve("slow-git")
        Files.writeString(
            script,
            """
            #!/bin/sh
            case "$*" in
              *--version*) echo "git version 2.45.0"; exit 0 ;;
              *"config --get core.fsmonitor"*) echo false; exit 0 ;;
            esac
            /bin/sleep 60 &
            echo > "$started/${'$'}!"
            wait
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return script
    }

    @Test
    fun a_fourth_diff_is_refused_at_once_and_cancelled_diffs_kill_their_git() =
        runBlocking {
            val home = Files.createDirectories(dir.resolve("home"))
            val project = Files.createDirectories(home.resolve("weather-app"))
            val started = Files.createDirectories(dir.resolve("started"))
            // Longer than any wait below, so only a cancellation can end git in time.
            val differ = GitDiffer(FileScope(home, listOf(home)), git = slowGit(started), callTimeout = 50.seconds)

            val running =
                (1..3).map {
                    async(
                        Dispatchers.Default,
                    ) { differ.diff(project.toString(), DiffScope.HEAD, null) }
                }
            withTimeout(20_000) { while (started.listDirectoryEntries().size < 3) delay(20) }

            val refused =
                withTimeout(5_000) {
                    assertFailsWith<SessionException.Conflict> { differ.diff(project.toString(), DiffScope.HEAD, null) }
                }
            assertEquals(FileErrorCodes.READ_TIMED_OUT, refused.code)

            running.forEach { it.cancel() }
            withTimeout(5_000) { running.joinAll() }
            val children = started.listDirectoryEntries().map { it.name.toLong() }
            assertEquals(3, children.size)
            // A killed process can linger for a moment until it is reaped.
            val gone =
                (1..250).any {
                    children.none { pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) } ||
                        run {
                            delay(20)
                            false
                        }
                }
            assertTrue(gone, "git's children still run: $children")

            // The slots are free again: a new diff starts a git of its own.
            val next = async(Dispatchers.Default) { differ.diff(project.toString(), DiffScope.HEAD, null) }
            withTimeout(20_000) { while (started.listDirectoryEntries().size < 4) delay(20) }
            next.cancelAndJoin()
        }
}
