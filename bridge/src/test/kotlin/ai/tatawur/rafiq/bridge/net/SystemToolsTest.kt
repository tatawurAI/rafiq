package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.files.ProcessOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** How each tool's exit and absence turn into a listing, a one-off failure, or "this machine cannot". */
class SystemToolsTest {
    private fun finished(
        exit: Int,
        out: String = "",
        overflowed: Boolean = false,
    ) = ProcessOutcome.Finished(exit, out.toByteArray(), "", overflowed)

    @Test
    fun lsof_finding_nothing_is_an_empty_list_not_a_failure() {
        // lsof exits 1 when no file matches.
        assertEquals(ListenerSnapshot.Listed(emptyList()), LsofListeners(LSOF) { finished(1) }.list(emptySet()))
    }

    @Test
    fun a_missing_lsof_is_unavailable_and_a_slow_or_huge_one_is_a_one_off_failure() {
        assertEquals(
            ListenerSnapshot.Unavailable("lsof"),
            LsofListeners(LSOF) { ProcessOutcome.NotStarted }.list(emptySet()),
        )
        assertEquals(ListenerSnapshot.Failed, LsofListeners(LSOF) { ProcessOutcome.TimedOut }.list(emptySet()))
        assertEquals(ListenerSnapshot.Failed, LsofListeners(LSOF) { finished(0, overflowed = true) }.list(emptySet()))
    }

    @Test
    fun without_ss_linux_falls_back_to_proc_and_finds_owners_among_the_session_processes(
        @TempDir proc: Path,
    ) {
        writeProc(proc)
        val linux =
            LinuxListeners(
                ss = SS,
                run = { ProcessOutcome.NotStarted },
                proc = ProcListeners(proc, ByteOrder.LITTLE_ENDIAN),
            )

        val listed = linux.list(setOf(520L)) as ListenerSnapshot.Listed

        assertEquals(
            listOf(
                Listener(5173, 520, Binding.LOOPBACK_V4),
                Listener(5432, null, Binding.LOOPBACK_V4),
                Listener(8080, null, Binding.LOOPBACK_V6),
            ),
            listed.listeners,
        )
    }

    @Test
    fun proc_reports_every_holder_of_a_socket_so_one_outside_the_session_keeps_the_port_out(
        @TempDir proc: Path,
    ) {
        writeProc(proc)
        // The process outside the session holds the session's socket too, as after a fork.
        Files.createSymbolicLink(proc.resolve("600/fd/6"), Path.of("socket:[41001]"))

        val listed = ProcListeners(proc, ByteOrder.LITTLE_ENDIAN).list(setOf(520L, 600L)) as ListenerSnapshot.Listed

        assertEquals(
            listOf(Listener(5173, 520, Binding.LOOPBACK_V4), Listener(5173, 600, Binding.LOOPBACK_V4)),
            listed.listeners.filter { it.port == 5173 },
        )
        assertEquals(
            PortCheck.NotInSession,
            Eligibility.check(5173, listed.listeners, setOf(520L), emptyMap(), emptySet()),
        )
    }

    @Test
    fun an_ss_that_fails_also_falls_back_to_proc(
        @TempDir proc: Path,
    ) {
        writeProc(proc)
        val linux = LinuxListeners(ss = SS, run = { finished(1) }, proc = ProcListeners(proc, ByteOrder.LITTLE_ENDIAN))

        assertEquals(3, (linux.list(setOf(520L)) as ListenerSnapshot.Listed).listeners.size)
    }

    @Test
    fun a_machine_with_neither_ss_nor_proc_cannot_list_listeners(
        @TempDir empty: Path,
    ) {
        val linux = LinuxListeners(ss = SS, run = { ProcessOutcome.NotStarted }, proc = ProcListeners(empty))

        assertEquals(ListenerSnapshot.Unavailable("ss and /proc/net/tcp"), linux.list(setOf(520L)))
    }

    @Test
    fun tools_run_by_the_absolute_path_found_at_start_never_by_name() {
        val commands = mutableListOf<List<String>>()
        LsofListeners(LSOF) {
            commands += it
            finished(1)
        }.list(emptySet())
        LinuxListeners(SS, {
            commands += it
            finished(0)
        }).list(emptySet())
        PsProcessSource(PS) {
            commands += it
            finished(0)
        }.table()

        assertEquals(listOf(LSOF, SS, PS), commands.map { it.first() })
    }

    @Test
    fun the_first_executable_candidate_is_the_tool_and_none_is_a_missing_tool() {
        val present = setOf("/usr/bin/lsof", "/sbin/lsof")

        assertEquals("/usr/bin/lsof", locateTool(LSOF_PATHS) { it.toString() in present })
        assertEquals(null, locateTool(SS_PATHS) { false })
    }

    @Test
    fun a_tool_this_machine_lacks_is_unavailable_and_never_run(
        @TempDir empty: Path,
    ) {
        val never: (List<String>) -> ProcessOutcome = { error("ran $it") }

        assertEquals(ListenerSnapshot.Unavailable("lsof"), LsofListeners(null, never).list(emptySet()))
        assertEquals(
            ListenerSnapshot.Unavailable("ss and /proc/net/tcp"),
            LinuxListeners(null, never, ProcListeners(empty)).list(emptySet()),
        )
        assertEquals(null, PsProcessSource(null, never).table())
    }

    @Test
    fun a_system_with_no_supported_tool_is_unavailable() {
        val snapshot = ListenerSource.forThisSystem("Plan 9").list(emptySet())

        assertEquals(ListenerSnapshot.Unavailable::class, snapshot::class)
    }

    private fun writeProc(root: Path) {
        val header =
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout" +
                " inode\n"
        val tail = " 00000000:00000000 00:00000000 00000000  1000        0"
        Files.createDirectories(root.resolve("net"))
        Files.writeString(
            root.resolve("net/tcp"),
            header +
                "   0: 0100007F:1435 00000000:0000 0A$tail 41001 1\n" +
                "   1: 0100007F:1538 00000000:0000 0A$tail 41009 1\n",
        )
        Files.writeString(
            root.resolve("net/tcp6"),
            header +
                "   0: 00000000000000000000000001000000:1F90 00000000000000000000000000000000:0000 0A$tail 41002 1\n",
        )
        val fd = Files.createDirectories(root.resolve("520/fd"))
        Files.createSymbolicLink(fd.resolve("21"), Path.of("socket:[41001]"))
        Files.createSymbolicLink(fd.resolve("1"), Path.of("/dev/null"))
        // Another process holds the other sockets. It is not in the session, so its fd links are never read.
        Files.createSymbolicLink(
            Files.createDirectories(root.resolve("600/fd")).resolve("5"),
            Path.of("socket:[41009]"),
        )
    }

    private companion object {
        const val LSOF = "/usr/sbin/lsof"
        const val SS = "/usr/bin/ss"
        const val PS = "/bin/ps"
    }
}
