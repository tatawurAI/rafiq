package ai.tatawur.rafiq.bridge.setup

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The parts of `tailscale status --json` that `setup` uses. Tailscale documents this output as unstable, so only two
 * fields are read and anything unexpected gives an empty status instead of an error.
 *
 * @property running true when Tailscale reports the `Running` state, so this machine is signed in and connected.
 * @property dnsName this machine's MagicDNS name without the final dot, for example `box.example.ts.net`, or null
 *   when MagicDNS is off or the output did not have it.
 */
data class TailscaleStatus(
    val running: Boolean,
    val dnsName: String?,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Reads [output], the text `tailscale status --json` printed. Lines before the JSON are skipped: a CLI whose
         * version differs from the running daemon, as with Homebrew's `tailscale` beside the Tailscale app, warns
         * on stderr first, and setup reads both streams together.
         */
        fun parse(output: String): TailscaleStatus {
            val start = JSON_START.find(output)?.range?.first ?: 0
            val root =
                try {
                    json.parseToJsonElement(output.substring(start)) as? JsonObject
                } catch (_: SerializationException) {
                    null
                } ?: return TailscaleStatus(running = false, dnsName = null)
            val state = (root["BackendState"] as? JsonPrimitive)?.contentOrNull
            val name =
                ((root["Self"] as? JsonObject)?.get("DNSName") as? JsonPrimitive)
                    ?.contentOrNull
                    ?.trim()
                    ?.removeSuffix(".")
                    ?.lowercase()
                    ?.takeIf { HOST_NAME.matches(it) }
            return TailscaleStatus(running = state == "Running", dnsName = name)
        }

        // The first line that opens a JSON object.
        private val JSON_START = Regex("^\\{", RegexOption.MULTILINE)

        // A DNS name of letters, digits, hyphens and dots, so nothing else ends up in the settings file.
        private val HOST_NAME = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")
    }
}
