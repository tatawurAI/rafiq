package ai.tatawur.rafiq.bridge.preview

import java.security.SecureRandom

/**
 * An open preview: a dev server port of one session, published on one slot.
 *
 * @property id 128 random bits, unique across the bridge, so the open route needs no session in its path.
 * @property port the dev server's port on your server.
 * @property label `<command> on port <n>`, already cleaned. Untrusted text that the app shows as plain text.
 * @property origin the preview's public origin, `https://<host>:<public port>`, with no path.
 */
class Preview(
    val id: String,
    val sessionId: String,
    val port: Int,
    val slot: PreviewSlot,
    val label: String,
    val origin: String,
) {
    override fun toString(): String =
        "Preview(id=$id, sessionId=$sessionId, port=$port, slot=${slot.publicPort}:${slot.localPort})"
}

/** What [PreviewRegistry.lookup] knows about an id. */
sealed interface PreviewLookup {
    data class Open(
        val preview: Preview,
    ) : PreviewLookup

    /** The preview existed and ended. */
    data object Ended : PreviewLookup

    data object Unknown : PreviewLookup
}

/**
 * Which previews are open, on which slots, for which session and port (ADR 0015, "Slots" and "Detection").
 *
 * - A slot holds one preview at a time. When none is free, a new port gets no preview and no card: it waits until
 *   a slot frees, as the ADR says ("with two slots, a third dev server waits").
 * - A port has at most one preview, whichever session asked first. A port claimed by one session is not offered by
 *   another.
 * - The ids of ended previews are remembered, up to [MAX_ENDED], so the open route can answer "ended" and not
 *   "unknown".
 *
 * Thread-safe: every method holds one lock, and nothing slow runs under it except [claim]'s `bind`, which binds a
 * loopback socket.
 *
 * @param host the host in preview URLs.
 */
class PreviewRegistry(
    private val slots: List<PreviewSlot>,
    private val host: String,
    private val random: SecureRandom = SecureRandom(),
) {
    private val lock = Any()
    private val open = LinkedHashMap<String, Preview>()
    private val ended =
        object : LinkedHashMap<String, Unit>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > MAX_ENDED
        }

    /** Every open preview. */
    fun all(): List<Preview> = synchronized(lock) { open.values.toList() }

    /** The open preview on [slot], if any. */
    fun onSlot(slot: PreviewSlot): Preview? = synchronized(lock) { open.values.firstOrNull { it.slot == slot } }

    /** What is known about [id]. */
    fun lookup(id: String): PreviewLookup =
        synchronized(lock) {
            open[id]?.let(PreviewLookup::Open) ?: if (id in ended) PreviewLookup.Ended else PreviewLookup.Unknown
        }

    /** True when any session's open preview is on [port]. */
    fun claimed(port: Int): Boolean = synchronized(lock) { open.values.any { it.port == port } }

    /**
     * Gives [port] of [sessionId] a preview on the first free slot that [bind] accepts. [bind] starts the slot's
     * listener and returns false when it cannot, and that slot is then passed over for this claim. Returns null
     * when the port already has a preview or no slot could be used.
     */
    fun claim(
        sessionId: String,
        port: Int,
        label: String,
        bind: (Preview) -> Boolean,
    ): Preview? =
        synchronized(lock) {
            if (open.values.any { it.port == port }) return null
            val busy = open.values.map { it.slot }.toSet()
            for (slot in slots.filterNot(busy::contains)) {
                val preview = Preview(newId(), sessionId, port, slot, label, "https://$host:${slot.publicPort}")
                if (bind(preview)) {
                    open[preview.id] = preview
                    return preview
                }
            }
            null
        }

    /** Ends [id] and frees its slot. Returns the preview, or null when it was not open. */
    fun end(id: String): Preview? =
        synchronized(lock) {
            open.remove(id)?.also { ended[id] = Unit }
        }

    /** Records [id] as ended without it having been open in this run, for previews a restart left in the log. */
    fun markEnded(id: String) = synchronized(lock) { ended[id] = Unit }

    private fun newId(): String =
        "pv_" + ByteArray(ID_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        /** How many ended ids are remembered. */
        const val MAX_ENDED = 1024
        private const val ID_BYTES = 16
    }
}
