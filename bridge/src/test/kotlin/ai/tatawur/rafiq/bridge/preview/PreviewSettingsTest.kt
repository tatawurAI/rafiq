package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.BridgeConfig
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class PreviewSettingsTest {
    private val host = "server.example.ts.net"

    private fun config(vararg values: Pair<String, String>) =
        BridgeConfig.fromEnvironment(mapOf("RAFIQ_ALLOWED_HOSTS" to host) + values.toMap())

    @Test
    fun previews_are_off_without_slots() {
        val previews = config().previews
        assertFalse(previews.enabled)
        assertNull(previews.host)
    }

    @Test
    fun slots_are_read_in_order_and_the_host_defaults_to_the_only_ts_net_name() {
        val previews = config("RAFIQ_PREVIEW_SLOTS" to "8443:18443, 10000:18444").previews
        assertEquals(listOf(PreviewSlot(8443, 18443), PreviewSlot(10000, 18444)), previews.slots)
        assertEquals(host, previews.host)
        assertEquals(setOf(8443, 18443, 10000, 18444), previews.reservedPorts)
    }

    @Test
    fun an_explicit_host_wins() {
        val previews =
            BridgeConfig
                .fromEnvironment(
                    mapOf(
                        "RAFIQ_ALLOWED_HOSTS" to "a.example.ts.net,b.example.ts.net",
                        "RAFIQ_PREVIEW_SLOTS" to "8443:18443",
                        "RAFIQ_PREVIEW_HOST" to "B.example.ts.net",
                    ),
                ).previews
        assertEquals("b.example.ts.net", previews.host)
    }

    @Test
    fun bad_values_fail_the_start_naming_the_variable() {
        val cases =
            listOf(
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:abc") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "443:18443") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:80") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:70000") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:18443,8443:18444") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:8740") to "RAFIQ_PREVIEW_SLOTS",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:18443", "RAFIQ_PREVIEW_HOST" to "https://x.ts.net") to
                    "RAFIQ_PREVIEW_HOST",
                mapOf("RAFIQ_PREVIEW_SLOTS" to "8443:18443", "RAFIQ_PREVIEW_HOST" to "x.ts.net:8443") to
                    "RAFIQ_PREVIEW_HOST",
            )
        for ((values, variable) in cases) {
            val failure =
                assertFailsWith<IllegalArgumentException>(values.toString()) { config(*values.toList().toTypedArray()) }
            assertContains(failure.message.orEmpty(), variable)
        }
    }

    @Test
    fun slots_without_a_host_to_use_fail_the_start() {
        for (hosts in listOf("", "a.example.ts.net,b.example.ts.net")) {
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    BridgeConfig.fromEnvironment(
                        mapOf(
                            "RAFIQ_ALLOWED_HOSTS" to hosts,
                            "RAFIQ_PREVIEW_SLOTS" to "8443:18443",
                        ),
                    )
                }
            assertContains(failure.message.orEmpty(), "RAFIQ_PREVIEW_HOST")
        }
    }
}
