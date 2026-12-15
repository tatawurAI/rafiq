package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.auth.AuthFlows
import ai.tatawur.rafiq.bridge.auth.RedirectRefusal
import ai.tatawur.rafiq.bridge.tmux.TerminalGate
import ai.tatawur.rafiq.bridge.tmux.TerminalSettings
import ai.tatawur.rafiq.bridge.tmux.TestTmux
import ai.tatawur.rafiq.bridge.tmux.TmuxServer
import ai.tatawur.rafiq.bridge.tmux.eventually
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A process started in a plain tmux shell, with no agent and no hooks, is the tmux session's for the redirect sign-in
 * a tapped link starts (ADR 0017, part 3): the real `tmux`, `ps` and `lsof` or `ss` of this machine.
 */
@Timeout(60)
class TmuxSessionPortsTest {
    @Test
    fun a_listener_started_in_a_tmux_pane_is_the_sessions_and_its_sign_in_opens() =
        runBlocking<Unit> {
            assumeListenersCanBeListed()
            TestTmux().use { tmux ->
                val dir = Files.createTempDirectory("rafiq-tmux-ports")
                val portFile = dir.resolve("port")
                val java =
                    ProcessHandle
                        .current()
                        .info()
                        .command()
                        .orElseThrow()
                // The pane's shell starts the listener, as `gh auth login --web` would start its callback server.
                tmux.tmux(
                    "new-session",
                    "-d",
                    "-s",
                    "weather-app",
                    "-e",
                    "CLASSPATH=${System.getProperty("java.class.path")}",
                    "sh",
                    "-c",
                    "'$java' ${ListenOnce::class.java.name} > '$portFile'",
                )
                tmux.newSession("docs-site")
                eventually(
                    "the listener printed its port",
                ) { Files.exists(portFile) && portFile.readText().isNotBlank() }
                val port = portFile.readText().trim().toInt()
                val gate =
                    TerminalGate(
                        TerminalSettings(enabled = true, sessions = setOf("weather-app", "docs-site")),
                        TmuxServer(tmux.socket),
                    )
                val ports =
                    SystemSessionPorts(
                        roots = BridgeSessionRoots(agentProcessId = { null }, tmux = gate),
                        reserved = { emptySet() },
                    )

                assertIs<PortCheck.Eligible>(ports.check("tmux-weather-app", port))
                assertEquals(PortCheck.NotInSession, ports.check("tmux-docs-site", port))

                val flows = AuthFlows(ports = ports)
                assertIs<AuthFlows.Opened>(flows.openRedirect("tmux-weather-app", "example.com", signInUrl(port)))
                assertEquals<AuthFlows.RedirectStart>(
                    AuthFlows.Refused(RedirectRefusal.PORT_NOT_IN_SESSION),
                    flows.openRedirect("tmux-docs-site", "example.com", signInUrl(port)),
                )
                dir.toFile().deleteRecursively()
            }
        }

    private fun signInUrl(port: Int) =
        "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=st-1" +
            "&redirect_uri=http%3A%2F%2Flocalhost%3A$port%2Fcallback"

    private fun assumeListenersCanBeListed() {
        val snapshot = ListenerSource.forThisSystem().list(emptySet())
        val ok = snapshot is ListenerSnapshot.Listed
        check(ok || System.getenv("CI") == null) { "This test needs lsof or ss, and CI has neither: $snapshot" }
        assumeTrue(ok, "no tool to list listeners: $snapshot")
    }
}
