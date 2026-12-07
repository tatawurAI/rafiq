package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The real tools on this machine: `ps` and `lsof` on macOS, `ss` or `/proc` on Linux. A child process listens, and
 * the bridge must see it as the session's, while a listener of the test itself, outside the tree, is refused.
 */
class SessionPortsRealProcessTest {
    @Test
    fun a_listening_grandchild_of_the_root_is_seen_and_a_listener_outside_the_tree_is_refused() =
        runBlocking {
            assumeListenersCanBeListed()
            val java =
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElseThrow()
            // The shell is the session's root and the listener is its child, as a dev server under an agent would be.
            val root =
                ProcessBuilder(
                    "sh",
                    "-c",
                    "\"$0\" -cp \"$1\" ${ListenOnce::class.java.name}; exit 0",
                    java,
                    System.getProperty("java.class.path"),
                ).start()
            try {
                val port =
                    root.inputStream
                        .bufferedReader()
                        .readLine()
                        .trim()
                        .toInt()
                val ports = SystemSessionPorts(roots = { setOf(root.pid()) }, reserved = { emptySet() })

                val found = assertIs<PortCheck.Eligible>(ports.check("ses_1", port)).port

                assertEquals(
                    root.pid(),
                    ProcessHandle
                        .of(found.pid)
                        .flatMap { it.parent() }
                        .map { it.pid() }
                        .orElse(-1),
                )
                assertEquals(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), found.address)
                assertEquals(listOf(port), ports.ports("ses_1").map { it.port })

                ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { outside ->
                    assertEquals(PortCheck.NotInSession, ports.check("ses_1", outside.localPort))
                }
                val reservedPorts = SystemSessionPorts(roots = { setOf(root.pid()) }, reserved = { setOf(port) })
                assertEquals(PortCheck.Reserved, reservedPorts.check("ses_1", port))

                root.outputStream.close()
                root.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)
                assertEquals(PortCheck.Unknown, ports.check("ses_1", port), "a root that exited has no tree")
            } finally {
                root.descendants().forEach { it.destroyForcibly() }
                root.destroyForcibly()
            }
        }

    private fun assumeListenersCanBeListed() {
        val snapshot = ListenerSource.forThisSystem().list(emptySet())
        val ok = snapshot is ListenerSnapshot.Listed
        // CI must have the tool. A silent skip there would hide this test.
        check(ok || System.getenv("CI") == null) { "This test needs lsof or ss, and CI has neither: $snapshot" }
        assumeTrue(ok, "no tool to list listeners: $snapshot")
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
