package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.Session

/**
 * One session as its view opens it: a loading state until the chat has caught up with your server, then the
 * folded state. The view draws the timeline once, from the first [Ready], so a long replay never shows as a
 * run of messages and working lines streaming in.
 */
sealed interface SessionLoad {
    /**
     * The chat is still catching up.
     *
     * @property session the cached session, so the header can name it while the chat loads. Null when the
     *   cache has never seen it.
     * @property progress how far the catch-up has come, once it has taken long enough to be worth counting.
     *   Null before that.
     */
    data class Loading(
        val session: Session?,
        val progress: CatchUpProgress? = null,
    ) : SessionLoad

    /** The chat is caught up, or cannot catch up now and shows what the cache has. Every later state is live. */
    data class Ready(
        val state: SessionScreenState,
    ) : SessionLoad
}

/**
 * How many of the updates the app was missing when the session opened have arrived, counted in `seq`.
 *
 * @property applied updates folded so far.
 * @property total updates the app was missing when the session opened.
 */
data class CatchUpProgress(
    val applied: Long,
    val total: Long,
)
