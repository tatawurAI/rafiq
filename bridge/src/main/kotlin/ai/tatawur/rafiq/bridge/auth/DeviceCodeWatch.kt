package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload

/**
 * The device-code card of one session: at most one at a time, tied to the command that printed it.
 *
 * Each call returns the events to log, often none. The same code seen again is the same card. A different code
 * from the same command replaces the card in place, and one from another command clears the old card first, as
 * [AuthOutcome.SUPERSEDED]. The card is cleared when its command finishes ([finished]) or the turn or session
 * ends ([clear]).
 *
 * Not thread-safe. Its owner calls it from the one coroutine that writes the session's events.
 *
 * @param newId the id of a new card. Ids are opaque to the app.
 */
class DeviceCodeWatch(
    private val newId: () -> String,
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
        val current = card
        return when {
            sighting == null || current?.sighting == sighting -> {
                emptyList()
            }

            current != null && current.source == source -> {
                card = Card(current.id, source, sighting)
                listOf(required(current.id, sighting))
            }

            else -> {
                val next = Card(newId(), source, sighting)
                card = next
                listOfNotNull(
                    current?.let { EventPayload.AuthResolved(it.id, AuthOutcome.SUPERSEDED) },
                    required(next.id, sighting),
                )
            }
        }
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
        return listOf(EventPayload.AuthResolved(current.id, outcome))
    }

    private fun required(
        id: String,
        sighting: DeviceCodeSighting,
    ) = EventPayload.AuthRequired(
        id = id,
        provider = sighting.provider,
        kind = AuthKind.DEVICE_CODE,
        url = sighting.url,
        code = sighting.code,
    )
}
