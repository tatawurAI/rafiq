package ai.tatawur.rafiq.widget

/**
 * When [CoverScreenMemory] writes to disk, free of Android so it runs in JVM tests.
 *
 * A change of session or of the tapped flag is written at once, and so is every tap. A render that only moves
 * the time is written at most once every [REFRESH_EVERY_MS]. The memory writes only while the main screen is
 * off, so this bounds the disk cost to while the phone is closed with cards showing, and still keeps the time
 * close to when the cover screen last showed the card.
 */
object CoverMemoryWrite {
    /**
     * The most often a render that only moves the time is written: the cover screen's calm redraw interval, so
     * each calm redraw writes and a faster one does not. Longer than that, a write would skip calm redraws.
     */
    const val REFRESH_EVERY_MS = Recheck.CALM_MS

    /**
     * How old the remembered time may be and still count as the cover screen showing it just now: two and a half
     * refresh periods. The oldest it gets is a quick redraw ([Recheck.SOON_MS]) without a write, then a calm
     * one, and the unlock after you unfold takes some of the rest.
     */
    const val FRESH_FOR_MS = REFRESH_EVERY_MS * 5 / 2

    /**
     * True when [next] must be written over [previous].
     *
     * @param tap true when you acted on a card, which is always written.
     */
    fun shouldWrite(
        previous: CoverShown?,
        next: CoverShown?,
        tap: Boolean,
    ): Boolean =
        when {
            next == previous -> false
            tap || next == null || previous == null -> true
            next.sessionId != previous.sessionId || next.tapped != previous.tapped -> true
            else -> next.atMs - previous.atMs !in 0 until REFRESH_EVERY_MS
        }
}
