package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.protocol.api.PreviewPath
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A ticket just issued by [PreviewTickets.issue]. [value] goes into the URL of the open route's answer once and is
 * never kept or logged.
 */
class IssuedTicket(
    val value: String,
    val expiresAtMs: Long,
) {
    // Holds a credential, so it must never print one.
    override fun toString(): String = "IssuedTicket(value=<redacted>, expiresAtMs=$expiresAtMs)"
}

/**
 * A cookie just set by [PreviewTickets.redeem]. [value] goes into one `Set-Cookie` header and is never kept or
 * logged.
 */
class IssuedCookie(
    val value: String,
    val deviceId: String,
) {
    // Holds a credential, so it must never print one.
    override fun toString(): String = "IssuedCookie(value=<redacted>, deviceId=$deviceId)"
}

/** What [PreviewTickets.swap] did with a ticket. */
sealed interface Redemption {
    /**
     * The ticket was good: [cookie] is the preview's cookie, a credential, and [path] is where the ticket was issued
     * to land, already accepted by [PreviewPath]. Its query can carry a token, so it is never printed either.
     */
    class Granted(
        val cookie: IssuedCookie,
        val path: String = PreviewPath.ROOT,
    ) : Redemption {
        override fun toString(): String = "Granted(device=${cookie.deviceId})"
    }

    /**
     * The ticket was refused for [reason], one of the codes below. [deviceId] is the device it was issued to, or
     * null when the ticket is unknown.
     */
    data class Refused(
        val reason: String,
        val deviceId: String?,
    ) : Redemption

    companion object {
        /** No such ticket, or it was used already. A used ticket is forgotten, so the two look the same. */
        const val UNKNOWN = "ticket_unknown"

        /** The ticket is older than its lifetime. */
        const val EXPIRED = "ticket_expired"

        /** The ticket was issued for another preview. */
        const val OTHER_PREVIEW = "ticket_other_preview"

        /** The ticket's device was revoked since. */
        const val DEVICE_NOT_ACTIVE = "device_not_active"

        /** The request carried no ticket, or more than the ticket. */
        const val MISSING = "ticket_missing"
    }
}

/**
 * The tickets and cookies that let a phone into a preview (ADR 0015, "Opening").
 *
 * - A ticket is 128 random bits, valid [ticketLifetime], usable once, bound to one preview and the device that asked
 *   for it. It remembers the path to land on once it is swapped. Any use spends it, whether or not it was the right
 *   preview, so a ticket that leaked is good for one try at most.
 * - Redeeming a ticket gives a cookie of 256 random bits for the same preview and device, valid [cookieLifetime].
 *   The device is the ticket's, so a revoked device loses every cookie it got at once, through the check on each
 *   request.
 *
 * Only SHA-256 digests are kept, so a heap dump or a log of this class's state holds nothing that opens a preview.
 *
 * @param now the time in milliseconds since the Unix epoch. Tests pass their own.
 */
class PreviewTickets(
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val ticketLifetime: Duration = TICKET_LIFETIME,
    private val cookieLifetime: Duration = COOKIE_LIFETIME,
) {
    private class Grant(
        val previewId: String,
        val deviceId: String,
        val expiresAtMs: Long,
        val path: String = PreviewPath.ROOT,
    )

    private val tickets = ConcurrentHashMap<Digest, Grant>()
    private val cookies = ConcurrentHashMap<Digest, Grant>()

    /** A new ticket for [deviceId] into [previewId] that lands on [path], which [PreviewPath] accepted. */
    fun issue(
        previewId: String,
        deviceId: String,
        path: String = PreviewPath.ROOT,
    ): IssuedTicket {
        dropExpired()
        val value = randomValue(TICKET_BYTES)
        val expiresAtMs = now() + ticketLifetime.inWholeMilliseconds
        tickets[Digest.of(value)] = Grant(previewId, deviceId, expiresAtMs, path)
        return IssuedTicket(value, expiresAtMs)
    }

    /**
     * Spends [ticket] and returns a cookie for [previewId], or null when the ticket is unknown, already used,
     * expired, issued for another preview, or its device is no longer active by [deviceActive].
     */
    suspend fun redeem(
        ticket: String,
        previewId: String,
        deviceActive: suspend (String) -> Boolean,
    ): IssuedCookie? = (swap(ticket, previewId, deviceActive) as? Redemption.Granted)?.cookie

    /** As [redeem], but a refusal says why, for the audit log. */
    suspend fun swap(
        ticket: String,
        previewId: String,
        deviceActive: suspend (String) -> Boolean,
    ): Redemption {
        // Removed before any check, so two requests with the same ticket cannot both pass.
        val grant = tickets.remove(Digest.of(ticket))
        val refusal =
            when {
                grant == null -> Redemption.UNKNOWN
                grant.previewId != previewId -> Redemption.OTHER_PREVIEW
                grant.expiresAtMs <= now() -> Redemption.EXPIRED
                !deviceActive(grant.deviceId) -> Redemption.DEVICE_NOT_ACTIVE
                else -> null
            }
        if (grant == null || refusal != null) return Redemption.Refused(refusal ?: Redemption.UNKNOWN, grant?.deviceId)
        val value = randomValue(COOKIE_BYTES)
        cookies[Digest.of(value)] = Grant(previewId, grant.deviceId, now() + cookieLifetime.inWholeMilliseconds)
        return Redemption.Granted(IssuedCookie(value, grant.deviceId), grant.path)
    }

    /** The device a cookie of [previewId] belongs to, or null when the cookie is unknown, expired or another's. */
    fun deviceFor(
        cookie: String,
        previewId: String,
    ): String? {
        val key = Digest.of(cookie)
        val grant = cookies[key]
        if (grant != null && grant.expiresAtMs <= now()) cookies.remove(key, grant)
        return grant?.takeIf { it.expiresAtMs > now() && it.previewId == previewId }?.deviceId
    }

    /** Forgets every ticket and cookie of [previewId], when it ends. */
    fun forget(previewId: String) {
        tickets.values.removeIf { it.previewId == previewId }
        cookies.values.removeIf { it.previewId == previewId }
    }

    private fun dropExpired() {
        val at = now()
        tickets.values.removeIf { it.expiresAtMs <= at }
        cookies.values.removeIf { it.expiresAtMs <= at }
    }

    private fun randomValue(bytes: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

    override fun toString(): String = "PreviewTickets(tickets=${tickets.size}, cookies=${cookies.size})"

    /** A SHA-256 digest with value equality, to key the maps. */
    private class Digest private constructor(
        private val bytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Digest && MessageDigest.isEqual(bytes, other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Digest"

        companion object {
            fun of(value: String): Digest = Digest(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
        }
    }

    companion object {
        /** How long a ticket from the open route works. */
        val TICKET_LIFETIME: Duration = 60.seconds

        /** How long the bridge accepts a preview cookie, whatever the browser keeps. */
        val COOKIE_LIFETIME: Duration = 12.hours

        private const val TICKET_BYTES = 16
        private const val COOKIE_BYTES = 32
    }
}
