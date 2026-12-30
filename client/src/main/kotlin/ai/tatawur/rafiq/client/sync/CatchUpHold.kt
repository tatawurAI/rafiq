package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.Reduction
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.Session

/**
 * Keeps a session's view on its loading state while its history arrives, then shows it once. Each method returns
 * what the view shows next, or null for nothing new. Once released, every state passes straight through, so a
 * reconnect later on applies events as they arrive.
 *
 * @param cached the fold of the cached events, or what the app knows of the session before it reads the cache.
 * @param header the session to name while it loads when the fold has none yet, as from the session list.
 */
internal class CatchUpHold(
    cached: SessionScreenState,
    private val header: Session? = cached.session,
) {
    private var latest = cached

    /** True until [release]. */
    var holding: Boolean = true
        private set

    /** What the view shows first: the loading state, with no spinner yet. */
    fun first(): SessionLoad = SessionLoad.Loading(latest.session ?: header, showProgress = false)

    /** The load has taken long enough to show a spinner, if it is still going. */
    fun slow(): SessionLoad? = if (holding) SessionLoad.Loading(latest.session ?: header, showProgress = true) else null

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

/**
 * One answer of `GET /sessions/{id}/events` folded into [start], up to any gap. Only the final state is kept: the
 * reducer copies a timeline per event, so keeping a state per event of a long answer would hold a copy of the chat
 * for every event in it.
 *
 * @property state the fold after the last event that applied.
 * @property applied the events that applied, in order, to cache.
 * @property gap the answer skipped a `seq`, so the fold stopped there.
 */
internal data class FoldedAnswer(
    val state: SessionScreenState,
    val applied: List<Event>,
    val gap: Boolean,
)

/** Folds [events] into [start] for [FoldedAnswer]. */
internal fun foldAnswer(
    start: SessionScreenState,
    events: List<Event>,
): FoldedAnswer {
    var state = start
    val applied = mutableListOf<Event>()
    for (event in events) {
        when (val reduction = SessionReducer.reduce(state, event)) {
            is Reduction.Applied -> {
                applied += event
                state = reduction.state
            }

            is Reduction.Ignored -> {
                Unit
            }

            is Reduction.Gap -> {
                return FoldedAnswer(state, applied, gap = true)
            }
        }
    }
    return FoldedAnswer(state, applied, gap = false)
}
