package ai.tatawur.rafiq.bridge.preview

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** ADR 0017, attack 6, from the gate's side: only real use of a preview keeps it from ending when idle. */
@Timeout(60)
class PreviewIdleUseTest {
    @Test
    fun a_refused_ticket_swap_does_not_count_as_use_of_the_preview() {
        PreviewRig().use { rig ->
            val preview = rig.openPreview()
            // Anyone on your tailnet, with no cookie and no valid ticket, only the right Host and Sec-Fetch-Site.
            repeat(2) { n ->
                rig.nowMs += 10.minutes.inWholeMilliseconds
                val reply = exchange(preview.slot.localPort, browserRequest("/__rafiq/enter?ticket=bogus"))
                assertEquals(403, reply.status)
                runBlocking { rig.previews.idleEnd.endIdle() }
                assertEquals(
                    n == 0,
                    rig.previews.registry
                        .all()
                        .isNotEmpty(),
                    "after ${(n + 1) * 10} minutes",
                )
            }
            assertTrue(
                rig.previews.registry
                    .all()
                    .isEmpty(),
                "20 minutes with no real use ends the preview",
            )
        }
    }
}
