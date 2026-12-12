package ai.tatawur.rafiq.bridge.server

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * At most [maxCalls] calls per device in any [window], counted before any other work. The preview open route and the
 * image upload use it. ADR 0015 lists 429 for the open route without a number, so it uses the sign-in relay's limit,
 * 10 a minute, which is far more than a person opening previews or attaching images needs.
 *
 * @param now the time in milliseconds since the Unix epoch.
 */
class PerDeviceRateLimit(
    private val maxCalls: Int = MAX_CALLS,
    private val window: Duration = 1.minutes,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val calls = HashMap<String, ArrayDeque<Long>>()

    /** Counts a call by [deviceId]. Null when it may go ahead, otherwise the seconds to wait. */
    fun take(deviceId: String): Long? =
        synchronized(calls) {
            val at = now()
            val windowMs = window.inWholeMilliseconds
            calls.values.forEach { times ->
                while (times.isNotEmpty() &&
                    at - times.first() >= windowMs
                ) {
                    times.removeFirst()
                }
            }
            calls.values.removeIf { it.isEmpty() }
            val times = calls.getOrPut(deviceId) { ArrayDeque() }
            if (times.size >= maxCalls) {
                maxOf(1, (times.first() + windowMs - at + MS - 1) / MS)
            } else {
                times.addLast(at)
                null
            }
        }

    private companion object {
        const val MAX_CALLS = 10
        const val MS = 1000L
    }
}
