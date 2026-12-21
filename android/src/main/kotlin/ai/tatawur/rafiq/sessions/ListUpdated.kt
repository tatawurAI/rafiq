package ai.tatawur.rafiq.sessions

/**
 * How long ago the session list last came from your server, rounded down to a whole unit: "just now" for the
 * first 10 seconds, then seconds, minutes, hours and days. The seconds change every second for the rest of
 * that first minute.
 */
sealed interface ListUpdated {
    data object JustNow : ListUpdated

    data class SecondsAgo(
        val seconds: Long,
    ) : ListUpdated

    data class MinutesAgo(
        val minutes: Long,
    ) : ListUpdated

    data class HoursAgo(
        val hours: Long,
    ) : ListUpdated

    data class DaysAgo(
        val days: Long,
    ) : ListUpdated

    companion object {
        private const val JUST_NOW_MS = 10_000L
        private const val SECOND_MS = 1_000L
        private const val MINUTE_MS = 60 * SECOND_MS
        private const val HOUR_MS = 60 * MINUTE_MS
        private const val DAY_MS = 24 * HOUR_MS

        /**
         * @param updatedAtMs when the list arrived, in milliseconds since the Unix epoch.
         * @param nowMs the wall clock on the same base. A time ahead of it, after the clock was set back,
         *   reads as just now.
         */
        fun of(
            updatedAtMs: Long,
            nowMs: Long,
        ): ListUpdated {
            val ageMs = nowMs - updatedAtMs
            return when {
                ageMs < JUST_NOW_MS -> JustNow
                ageMs < MINUTE_MS -> SecondsAgo(ageMs / SECOND_MS)
                ageMs < HOUR_MS -> MinutesAgo(ageMs / MINUTE_MS)
                ageMs < DAY_MS -> HoursAgo(ageMs / HOUR_MS)
                else -> DaysAgo(ageMs / DAY_MS)
            }
        }
    }
}
