package ai.tatawur.rafiq.bridge.tmux

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

@Timeout(60)
class TmuxServerTest {
    @TempDir
    lateinit var dir: Path

    private val tmux = TestTmux()
    private val holders = mutableListOf<Process>()

    @AfterEach
    fun cleanUp() {
        holders.forEach { it.destroyForcibly() }
        tmux.close()
    }

    @Test
    fun only_a_view_session_nobody_is_attached_to_is_killed_at_start() {
        tmux.newSession("base")
        // A view of another bridge that is running: it has a client attached.
        holders +=
            ProcessBuilder(
                "tmux",
                "-L",
                tmux.socket,
                "-C",
                "new-session",
                "-t",
                "base",
                "-s",
                "rafiq-view-aaaaaa-bbbbbbbb",
            ).redirectErrorStream(true)
                .also { it.environment().remove("TMUX") }
                .start()
        eventually("the live view is attached") { "rafiq-view-aaaaaa-bbbbbbbb" in tmux.sessionNames() }
        // A leftover of a bridge that died: no client. And two sessions of your own with similar names.
        tmux.tmux("new-session", "-d", "-t", "base", "-s", "rafiq-view-cccccc-dddddddd")
        tmux.newSession("rafiq-view-mine")
        tmux.newSession("rafiq-view-")

        runBlocking { tmux.server.killLeftoverViews() }

        assertEquals(
            setOf("base", "rafiq-view-aaaaaa-bbbbbbbb", "rafiq-view-mine", "rafiq-view-"),
            tmux.sessionNames().toSet(),
        )
    }

    @Test
    fun sessions_and_panes_read_the_same_with_no_locale_set_as_a_service_runs() {
        // A launchd agent or systemd unit often has no LANG. tmux then writes the tab between format fields as
        // "_", unless the bridge tells it to write UTF-8. The name stays ASCII: a JVM with no locale on Linux
        // cannot pass anything else to tmux as an argument.
        val name = "weather app"
        tmux.newSession(name)
        val noLocale = dir.resolve("tmux-without-locale")
        Files.writeString(noLocale, "#!/bin/sh\nunset LANG LC_ALL LC_CTYPE\nexec tmux \"\$@\"\n")
        noLocale.toFile().setExecutable(true)
        val server = TmuxServer(tmux.socket, noLocale.toString())

        val session = runBlocking { server.session(name) }
        val panes = runBlocking { server.panes() }

        assertEquals(name, session?.name, "the session is found by its exact name")
        assertEquals(listOf(name), panes.map { it.sessionName })
    }
}
