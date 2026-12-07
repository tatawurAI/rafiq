package ai.tatawur.rafiq.bridge.net

import kotlin.test.Test
import kotlin.test.assertEquals

class ProcessTreeTest {
    // The shape of `ps -A -o pid=,ppid=,comm=` on macOS: right-aligned numbers and a full path that may hold spaces.
    private val macOsPs =
        """
            1     0 /sbin/launchd
          400     1 /usr/sbin/sshd
          500   400 /bin/zsh
          510   500 /Applications/Some Editor.app/Contents/MacOS/Some Editor
          520   500 /opt/node/bin/node
          521   520 /opt/node/bin/esbuild
          600     1 /usr/local/bin/postgres
        garbage line
        """.trimIndent()

    @Test
    fun the_table_keeps_the_name_without_its_folder_even_with_spaces() {
        val table = ProcessTree.parse(macOsPs)

        assertEquals(ProcessEntry(510, 500, "Some Editor"), table[510])
        assertEquals(ProcessEntry(521, 520, "esbuild"), table[521])
        assertEquals(7, table.size)
    }

    @Test
    fun a_session_tree_holds_its_roots_and_their_descendants_and_nothing_else() {
        val table = ProcessTree.parse(macOsPs)

        assertEquals(setOf(500L, 510L, 520L, 521L), ProcessTree.descendants(setOf(500), table))
    }

    @Test
    fun a_root_that_exited_brings_nothing_in_and_a_detached_process_is_not_seen() {
        // 700 was the root and has exited. Its daemon re-parented itself to pid 1 and is no longer below anything.
        val table = ProcessTree.parse("1 0 launchd\n701 1 detached-server\n")

        assertEquals(emptySet(), ProcessTree.descendants(setOf(700), table))
    }

    @Test
    fun the_tree_stops_at_64_generations_below_a_root() {
        val chain = (1..100L).associateWith { ProcessEntry(it, it - 1, "sh") }

        val tree = ProcessTree.descendants(setOf(1), chain)

        assertEquals((1..65L).toSet(), tree)
    }

    @Test
    fun the_tree_stops_at_4096_processes() {
        val wide = (2..6000L).associateWith { ProcessEntry(it, 1, "worker") } + (1L to ProcessEntry(1, 0, "root"))

        assertEquals(ProcessTree.MAX_PROCESSES, ProcessTree.descendants(setOf(1), wide).size)
    }

    @Test
    fun a_process_listed_as_its_own_parent_does_not_loop() {
        val table = mapOf(0L to ProcessEntry(0, 0, "kernel_task"), 5L to ProcessEntry(5, 0, "sh"))

        assertEquals(setOf(0L, 5L), ProcessTree.descendants(setOf(0), table))
    }
}
