package ai.tatawur.rafiq.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The event model of a released build that knows fewer payload kinds, decoded through the same [FallbackSerializer].
 * Tests use it to show that a kind added later reaches that build as its unknown case, with the event intact.
 */
@Serializable
internal data class OlderEvent(
    @SerialName("session_id") val sessionId: String,
    @SerialName("seq") val seq: Long,
    @SerialName("ts_ms") val timestampMs: Long,
    @SerialName("payload") val payload: OlderPayload,
)

/** The payloads of [OlderEvent]: one known kind, and the unknown case that keeps the raw object. */
@Serializable(with = OlderPayloadSerializer::class)
internal sealed interface OlderPayload {
    @Serializable
    sealed interface Known : OlderPayload

    @Serializable
    @SerialName("preview_ended")
    data class PreviewEnded(
        @SerialName("id") val id: String,
    ) : Known

    data class Unknown(
        val raw: JsonObject,
    ) : OlderPayload {
        val type: String?
            get() = (raw["type"] as? JsonPrimitive)?.content
    }
}

internal object OlderPayloadSerializer :
    FallbackSerializer<OlderPayload, OlderPayload.Known>(
        serialName = "ai.tatawur.rafiq.protocol.OlderPayload",
        knownSerializer = OlderPayload.Known.serializer(),
    ) {
    override fun asKnown(value: OlderPayload): OlderPayload.Known? = value as? OlderPayload.Known

    override fun unknown(raw: JsonObject): OlderPayload = OlderPayload.Unknown(raw)

    override fun rawOf(value: OlderPayload): JsonObject = (value as OlderPayload.Unknown).raw
}
