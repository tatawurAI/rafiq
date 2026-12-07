package ai.tatawur.rafiq.bridge.preview

/**
 * One preview slot: a port `tailscale serve` publishes over HTTPS on your tailnet, and the loopback port the
 * bridge's proxy for that slot listens on. You run `tailscale serve --bg --https=<publicPort>
 * http://127.0.0.1:<localPort>` once at setup. The bridge never runs it.
 */
data class PreviewSlot(
    val publicPort: Int,
    val localPort: Int,
)

/**
 * Live previews (ADR 0015), from `RAFIQ_PREVIEW_SLOTS` and `RAFIQ_PREVIEW_HOST`. Previews are off, with no
 * watcher and no events, unless [slots] is not empty.
 *
 * @property slots the slots, in the order written. Their number is the number of previews open at once.
 * @property host the `*.ts.net` name in preview URLs, lowercase, with no port. Null when previews are off.
 */
class PreviewSettings(
    val slots: List<PreviewSlot>,
    val host: String?,
) {
    /** True when slots are configured. */
    val enabled: Boolean get() = slots.isNotEmpty()

    /** Every port of the slots, public and local. None of them is ever offered as a preview. */
    val reservedPorts: Set<Int> get() = slots.flatMap { listOf(it.publicPort, it.localPort) }.toSet()

    override fun toString(): String = "PreviewSettings(slots=${slots.map { "${it.publicPort}:${it.localPort}" }})"

    companion object {
        /** The variable that lists the slots, as `public:local` pairs separated by commas. */
        const val SLOTS = "RAFIQ_PREVIEW_SLOTS"

        /** The variable that names the host in preview URLs. */
        const val HOST = "RAFIQ_PREVIEW_HOST"

        /** Previews off. */
        val OFF = PreviewSettings(emptyList(), null)

        private const val MAX_PORT = 65_535
        private const val MIN_LOCAL_PORT = 1024
        private const val HTTPS_PORT = 443
        private const val TS_NET = ".ts.net"
        private val HOST_NAME = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")

        /**
         * Reads the settings with [read], which returns a trimmed value or null when unset.
         *
         * @param allowedHosts `RAFIQ_ALLOWED_HOSTS`, lowercase. With slots and no `RAFIQ_PREVIEW_HOST`, the host is
         *   the only `*.ts.net` name in it.
         * @param bridgePort the bridge's own port, which no slot may use.
         * @throws IllegalArgumentException naming the variable, when a value is malformed, a port is used twice or
         *   is the bridge's, a public port is 443, or the host cannot be decided.
         */
        fun fromEnvironment(
            read: (String) -> String?,
            allowedHosts: List<String>,
            bridgePort: Int,
        ): PreviewSettings {
            val slots = read(SLOTS)?.let { parseSlots(it, bridgePort) }.orEmpty()
            if (slots.isEmpty()) return OFF
            val host =
                read(HOST)?.lowercase()?.also { host ->
                    require(HOST_NAME.matches(host)) {
                        "$HOST must be a host name such as server.example.ts.net, with no scheme or port, got '$host'."
                    }
                } ?: defaultHost(allowedHosts)
            return PreviewSettings(slots, host)
        }

        private fun defaultHost(allowedHosts: List<String>): String {
            val names = allowedHosts.filter { it.endsWith(TS_NET) }.distinct()
            require(names.size == 1) {
                "$SLOTS is set, so previews need a host name. Set $HOST to your server's *.ts.net name: " +
                    "RAFIQ_ALLOWED_HOSTS has ${if (names.isEmpty()) "none" else "more than one"}."
            }
            return names.single()
        }

        private fun parseSlots(
            raw: String,
            bridgePort: Int,
        ): List<PreviewSlot> {
            val slots =
                raw.split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
                    val public = entry.substringBefore(':').trim().toIntOrNull()
                    val local = entry.substringAfter(':', "").trim().toIntOrNull()
                    require(public != null && local != null && public in 1..MAX_PORT && local in 1..MAX_PORT) {
                        "$SLOTS entries must look like public:local, for example 8443:18443, got '$entry'."
                    }
                    require(public != HTTPS_PORT) {
                        "$SLOTS must not use port 443, which is the bridge's own address, got '$entry'."
                    }
                    require(local >= MIN_LOCAL_PORT) {
                        "$SLOTS local ports must be $MIN_LOCAL_PORT or higher, got '$entry'."
                    }
                    PreviewSlot(public, local)
                }
            val ports = slots.flatMap { listOf(it.publicPort, it.localPort) }
            val repeated =
                ports
                    .groupBy { it }
                    .entries
                    .firstOrNull { it.value.size > 1 }
                    ?.key
            require(repeated == null) { "$SLOTS uses port $repeated more than once." }
            require(bridgePort !in ports) { "$SLOTS uses port $bridgePort, which is the bridge's own port." }
            return slots
        }
    }
}
