package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CatchUpProgress
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionScreenState

/**
 * Decides what a session's view sees while its socket replays what the cache is missing. Each method returns
 * what to show next, or null to show nothing new. Once released, the hold passes every state straight through,
 * so a reconnect later on applies events as they arrive.
 *
 * @param cached the fold of the cached events.
 * @param targetSeq the newest `seq` your server reported for the session in its last summary, or 0 for none.
 *   A cache already at or past it has nothing to wait for.
 */
internal class CatchUpHold(
    cached: SessionScreenState,
    private val targetSeq: Long,
) {
    private val startSeq = cached.lastSeq
    private var latest = cached
    private var counting = false

    /** True until the chat is caught up or cannot catch up now. */
    var holding: Boolean = targetSeq > startSeq
        private set

    /** What the view shows before the socket opens. */
    fun first(): SessionLoad = if (holding) SessionLoad.Loading(latest.session) else SessionLoad.Ready(latest)

    /** An event was cached and folded into [next]. */
    fun applied(next: SessionScreenState): SessionLoad? {
        latest = next
        return when {
            !holding -> SessionLoad.Ready(next)
            next.lastSeq >= targetSeq -> release()
            counting -> loading()
            else -> null
        }
    }

    /**
     * The socket is open and quiet, or the link is down. Either way no more replay is coming now, so the view
     * shows what it has: a stale target or a log that is shorter than the summary said must not hold it forever.
     */
    fun nothingMoreComing(): SessionLoad? = if (holding) release() else null

    /** Catching up has taken long enough that the view should count it out. */
    fun slow(): SessionLoad? {
        if (!holding) return null
        counting = true
        return loading()
    }

    private fun release(): SessionLoad {
        holding = false
        return SessionLoad.Ready(latest)
    }

    private fun loading(): SessionLoad =
        SessionLoad.Loading(
            latest.session,
            CatchUpProgress(applied = latest.lastSeq - startSeq, total = targetSeq - startSeq),
        )
}
