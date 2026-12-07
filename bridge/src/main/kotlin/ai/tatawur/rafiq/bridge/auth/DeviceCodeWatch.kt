package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload

/**
 * The device-code card of one session: at most one at a time, tied to the command that printed it.
 *
 * Each call returns the events to log, often none. The same code seen again is the same card. A different code,
 * from the same command or another, opens a new flow through [AuthFlows.openDeviceCode], which closes the old card
 * as [AuthOutcome.SUPERSEDED]. The card is cleared when its command finishes ([finished]) or the turn or session
 * ends ([clear]). A card that already closed some other way, by expiry for one, is not closed twice.
 *
 * Not thread-safe. Its owner calls it from the one coroutine that writes the session's events.
 *
 * @param sessionId the session whose output this watches.
 * @param flows the bridge's sign-ins, which check the URL and assign the card's id.
 */
class DeviceCodeWatch(
    private val sessionId: String,
    private val flows: AuthFlows,
) {
    private class Card(
        val id: String,
        val source: String,
        val sighting: DeviceCodeSighting,
    )

    private var card: Card? = null

    /** The command whose output put the current card up, or null when there is no card. */
    val activeSource: String?
        get() = card?.source

    /** What [source], a running command, printed so far turned out to hold [sighting], or nothing when null. */
    fun seen(
        source: String,
        sighting: DeviceCodeSighting?,
    ): List<EventPayload> {
        val opened =
            sighting
                ?.takeIf { it != card?.sighting }
                ?.let { flows.openDeviceCode(sessionId, it.provider, it.url, it.code) }
        if (opened != null && sighting != null) card = Card(opened.id, source, sighting)
        return opened?.events.orEmpty()
    }

    /** The command [source] finished, ending as [outcome]. Its card, if it has one, goes away. */
    fun finished(
        source: String,
        outcome: AuthOutcome,
    ): List<EventPayload> = if (card?.source == source) clear(outcome) else emptyList()

    /** Clears the card, whichever command it came from. */
    fun clear(outcome: AuthOutcome): List<EventPayload> {
        val current = card ?: return emptyList()
        card = null
        return listOfNotNull(flows.close(current.id, outcome))
    }
}
