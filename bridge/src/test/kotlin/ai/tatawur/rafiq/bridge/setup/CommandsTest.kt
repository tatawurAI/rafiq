package ai.tatawur.rafiq.bridge.setup

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandsTest {
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun run(vararg args: String): Int? =
        Commands.run(args.toList(), emptyMap(), PrintStream(out, true), PrintStream(err, true)) { "1.2.3-rc.4" }

    @Test
    fun no_arguments_start_the_bridge() {
        assertNull(run())
    }

    @Test
    fun version_prints_the_version_and_does_not_start_the_bridge() {
        for (flag in listOf("--version", "-V", "version")) {
            out.reset()
            assertEquals(0, run(flag), flag)
            assertEquals("rafiq-bridge 1.2.3-rc.4\n", out.toString(), flag)
        }
    }

    @Test
    fun help_prints_the_commands_and_does_not_start_the_bridge() {
        for (flag in listOf("--help", "-h", "help")) {
            out.reset()
            assertEquals(0, run(flag), flag)
            assertTrue("setup" in out.toString(), flag)
            assertTrue("--version" in out.toString(), flag)
        }
    }

    @Test
    fun an_unknown_argument_is_a_usage_error_and_does_not_start_the_bridge() {
        assertEquals(2, run("--port", "9000"))
        assertTrue("Unknown command: --port" in err.toString())
        assertTrue("Usage: rafiq-bridge" in err.toString())
        assertEquals("", out.toString())
    }
}
