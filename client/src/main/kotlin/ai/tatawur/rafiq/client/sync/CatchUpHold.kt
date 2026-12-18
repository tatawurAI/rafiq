package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionScreenState

/**
 * Keeps a session's view on its loading state while its history arrives, then shows it once. Each method returns
 * what the view shows next, or null for nothing new. Once released, every state passes straight through, so a
 * reconnect later on applies events as they arrive.
 *
 * @param cached the fold of the cached events.
 */
internal class CatchUpHold(
    cached: SessionScreenState,
) {
    private var latest = cached

    /** True until [release]. */
    var holding: Boolean = true
        private set

    /** What the view shows first. */
    fun first(): SessionLoad = SessionLoad.Loading(latest.session)

    /** An event was cached and folded into [next]. */
    fun applied(next: SessionScreenState): SessionLoad? {
        latest = next
        return if (holding) null else SessionLoad.Ready(next)
    }

    /** The history is in, or cannot come now: show what there is. */
    fun release(): SessionLoad? {
        if (!holding) return null
        holding = false
        return SessionLoad.Ready(latest)
    }
}
