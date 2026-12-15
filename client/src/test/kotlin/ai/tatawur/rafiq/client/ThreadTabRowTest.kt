package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ThreadKind
import kotlin.test.Test
import kotlin.test.assertEquals

class ThreadTabRowTest {
    private val now = 100 * 60_000L
    private val main = ThreadTab("main", null, ThreadKind.MAIN, "Main", AgentState.DONE, 0)

    private fun done(id: String) = ThreadTab(id, "main", ThreadKind.SUBAGENT, id, AgentState.DONE, 0)

    private fun ids(row: ThreadTabRow) = row.shown.map { it.id }

    @Test
    fun a_working_subagent_shows_however_old_its_last_activity() {
        val working = done("sub").copy(status = AgentState.WORKING)

        val row = threadTabRow(listOf(main, working), mapOf("sub" to 0L), selectedId = "main", nowMs = now)

        assertEquals(listOf("main", "sub"), ids(row))
        assertEquals(0, row.earlier)
    }

    @Test
    fun a_subagent_with_an_open_approval_shows_however_old_its_last_activity() {
        val asking = done("sub").copy(openApprovals = 1)

        val row = threadTabRow(listOf(main, asking), mapOf("sub" to 0L), selectedId = "main", nowMs = now)

        assertEquals(listOf("main", "sub"), ids(row))
    }

    @Test
    fun the_open_tab_shows_however_old_its_last_activity() {
        val row = threadTabRow(listOf(main, done("sub")), mapOf("sub" to 0L), selectedId = "sub", nowMs = now)

        assertEquals(listOf("main", "sub"), ids(row))
    }

    @Test
    fun a_finished_subagent_shows_for_ten_minutes_after_its_last_activity_and_then_waits_behind_earlier() {
        val activity = mapOf("recent" to now - (9 * 60 + 59) * 1_000L, "old" to now - (10 * 60 + 1) * 1_000L)

        val row = threadTabRow(listOf(main, done("old"), done("recent")), activity, selectedId = "main", nowMs = now)

        assertEquals(listOf("main", "recent"), ids(row))
        assertEquals(1, row.earlier)
    }

    @Test
    fun a_subagent_with_no_known_activity_counts_as_earlier() {
        val row = threadTabRow(listOf(main, done("sub")), emptyMap(), selectedId = "main", nowMs = now)

        assertEquals(listOf("main"), ids(row))
        assertEquals(1, row.earlier)
    }

    @Test
    fun when_none_is_left_out_there_is_no_earlier_tab() {
        val row = threadTabRow(listOf(main, done("sub")), mapOf("sub" to now), selectedId = "main", nowMs = now)

        assertEquals(listOf("main", "sub"), ids(row))
        assertEquals(0, row.earlier)
    }

    @Test
    fun after_you_tap_earlier_every_tab_shows_in_order() {
        val threads = listOf(main, done("old"), done("recent"))

        val row = threadTabRow(threads, mapOf("recent" to now), selectedId = "main", nowMs = now, showEarlier = true)

        assertEquals(listOf("main", "old", "recent"), ids(row))
        assertEquals(0, row.earlier)
    }
}
