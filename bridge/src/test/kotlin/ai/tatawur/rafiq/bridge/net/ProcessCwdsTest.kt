package ai.tatawur.rafiq.bridge.net

import ai.tatawur.rafiq.bridge.files.ProcessOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Working folders for port labels: one tool run for many processes, and which folders are never named. */
class ProcessCwdsTest {
    @Test
    fun lsof_reads_every_asked_pid_in_one_run_and_keeps_only_those() {
        val runs = mutableListOf<List<String>>()
        val out = "p520\nfcwd\nn/srv/projects/weather-app\np611\nfcwd\nn/srv/projects/docs-site\np999\nfcwd\nn/tmp\n"
        val lsof =
            LsofCwds("/usr/sbin/lsof") {
                runs += it
                ProcessOutcome.Finished(1, out.toByteArray(), "", false)
            }

        val found = lsof.cwds(setOf(611L, 520L))

        assertEquals(listOf(listOf("/usr/sbin/lsof", "-a", "-p", "520,611", "-d", "cwd", "-Fn")), runs)
        assertEquals(mapOf(520L to "/srv/projects/weather-app", 611L to "/srv/projects/docs-site"), found)
    }

    @Test
    fun a_failed_slow_or_huge_lsof_is_a_failed_attempt_and_a_missing_one_a_final_empty_answer() {
        val big = ProcessOutcome.Finished(0, "p1\nn/a\n".toByteArray(), "", true)
        val broken = ProcessOutcome.Finished(2, "".toByteArray(), "", false)
        for (outcome in listOf(ProcessOutcome.TimedOut, ProcessOutcome.NotStarted, big, broken)) {
            assertNull(LsofCwds("/usr/sbin/lsof") { outcome }.cwds(setOf(1L)), outcome.toString())
        }
        assertEquals(emptyMap(), LsofCwds(null) { error("no lsof, no run") }.cwds(setOf(1L)))
    }

    @Test
    fun linux_reads_the_cwd_link_and_skips_a_process_it_cannot_see(
        @TempDir proc: Path,
    ) {
        Files.createDirectories(proc.resolve("520"))
        Files.createSymbolicLink(proc.resolve("520/cwd"), Path.of("/srv/projects/weather-app"))

        assertEquals(mapOf(520L to "/srv/projects/weather-app"), ProcCwds(proc).cwds(setOf(520L, 611L)))
    }

    @Test
    fun the_folder_is_the_last_part_and_home_root_or_a_relative_path_name_nothing() {
        assertEquals("weather-app", Folders.name("/srv/projects/weather-app", "/home/someone"))
        assertEquals("weather-app", Folders.name("/srv/projects/weather-app/", "/home/someone"))
        assertEquals("someone", Folders.name("/home/someone", null))
        assertNull(Folders.name("/home/someone", "/home/someone"))
        assertNull(Folders.name("/home/someone/", "/home/someone"))
        assertNull(Folders.name("/", "/home/someone"))
        assertNull(Folders.name("", "/home/someone"))
        assertNull(Folders.name("weather-app", null))
    }
}
