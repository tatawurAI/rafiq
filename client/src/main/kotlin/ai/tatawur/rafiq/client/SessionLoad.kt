package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.Session

/**
 * One session as its view opens it: a loading state until the history has arrived, then the folded state. The
 * view draws the timeline once, from the first [Ready], so a long history never shows as a run of messages and
 * working lines streaming in.
 */
sealed interface SessionLoad {
    /**
     * The history is still on its way.
     *
     * @property session the cached session, so the header can name it while the chat loads. Null when the
     *   cache has never seen it.
     */
    data class Loading(
        val session: Session?,
    ) : SessionLoad

    /** The history is in, or cannot come now and the view shows what the cache has. Every later state is live. */
    data class Ready(
        val state: SessionScreenState,
    ) : SessionLoad
}
