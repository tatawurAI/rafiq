package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.protocol.EventPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** ADR 0017, attack 6: a preview left open in a pocket ends after 15 minutes with no request, and frees its slot. */
@OptIn(ExperimentalCoroutinesApi::class)
@Timeout(60)
class PreviewIdleEndTest {
    private val slot = PreviewSlot(8443, 18443)
    private val preview =
        Preview("pv_a", "ses_a", 5173, slot, "node on port 5173", "https://server.example.ts.net:8443")

    @Test
    fun a_preview_with_no_request_for_fifteen_minutes_ends_and_one_used_since_does_not() =
        runTest {
            val lastUsed = mutableMapOf(preview.id to 0L)
            val ended = mutableListOf<String>()
            val idle =
                PreviewIdleEnd(
                    open = { listOf(preview).filter { it.id !in ended } },
                    lastUsedAt = lastUsed::get,
                    end = { ended += it },
                    now = { testScheduler.currentTime },
                )
            idle.start(backgroundScope)

            // A request at minute 10 moves the deadline to minute 25.
            advanceTimeBy(10.minutes)
            lastUsed[preview.id] = testScheduler.currentTime
            advanceTimeBy(14.minutes)
            runCurrent()
            assertTrue(ended.isEmpty(), "used 14 minutes ago")

            advanceTimeBy(1.minutes + PreviewIdleEnd.CHECK_EVERY)
            runCurrent()
            assertEquals(listOf(preview.id), ended)
        }

    @Test
    fun a_preview_whose_last_use_is_unknown_is_left_alone() =
        runTest {
            val ended = mutableListOf<String>()
            val idle = PreviewIdleEnd({ listOf(preview) }, { null }, { ended += it }, { testScheduler.currentTime })
            idle.start(backgroundScope)
            advanceTimeBy(60.minutes)
            assertTrue(ended.isEmpty())
        }

    @Test
    fun only_a_request_through_the_gate_counts_as_use_and_an_idle_preview_ends_through_the_proxy() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            val cookie = rig.enter(preview)
            assertEquals(rig.nowMs, rig.previews.proxy.lastUsedAt(preview.id))

            rig.nowMs += 10.minutes.inWholeMilliseconds
            assertEquals(200, exchange(preview.slot.localPort, browserRequest("/", cookie = cookie)).status)
            val usedAt = rig.nowMs
            assertEquals(usedAt, rig.previews.proxy.lastUsedAt(preview.id))

            // A request the gate refuses, such as one with no cookie, does not keep the preview alive.
            rig.nowMs += 10.minutes.inWholeMilliseconds
            assertEquals(403, exchange(preview.slot.localPort, browserRequest("/")).status)
            assertEquals(usedAt, rig.previews.proxy.lastUsedAt(preview.id))
            runBlocking { rig.previews.idleEnd.endIdle() }
            assertTrue(
                rig.previews.registry
                    .all()
                    .isNotEmpty(),
                "idle 10 minutes",
            )

            rig.nowMs += 5.minutes.inWholeMilliseconds
            runBlocking { rig.previews.idleEnd.endIdle() }
            assertTrue(
                rig.previews.registry
                    .all()
                    .isEmpty(),
            )
            assertEquals(listOf(preview.id), rig.events.mapNotNull { (it.second as? EventPayload.PreviewEnded)?.id })
            assertEquals(503, exchange(preview.slot.localPort, browserRequest("/", cookie = cookie)).status)
            assertEquals(OpenResult.Ended, rig.previews.open(preview.id, rig.deviceId))
        }
    }
}
