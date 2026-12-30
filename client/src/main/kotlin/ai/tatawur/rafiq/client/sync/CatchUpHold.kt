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
 * reconnect later on applies events as they arrive, until [rehold].
 *
 * A hold that outlasts its [deadline] shows the cached chat once, marked as catching up, and keeps holding: the
 * chat then moves once more, to where your server is, at [release] (ADR 0025).
 *
 * @param cached the fold of the cached events, or what the app knows of the session before it reads the cache.
 * @param header the session to name while it loads when the fold has none yet, as from the session list.
 */
internal class CatchUpHold(
    cached: SessionScreenState,
    private val header: Session? = cached.session,
) {
    private var latest = cached

    /** True until [release], and again after [rehold]. */
    var holding: Boolean = true
        private set

    // Held again after the view drew the chat: it keeps that chat on screen, never the loading state.
    private var shown = false

    // This hold outlasted its deadline, so a cached chat may show, marked as catching up.
    private var due = false

    // The chat this hold showed as catching up. One is enough: the next state is the caught-up one.
    private var staleShown = false

    /** What the view shows first: the loading state, with no spinner yet. */
    fun first(): SessionLoad = SessionLoad.Loading(latest.session ?: header, showProgress = false)

    /** The load has taken long enough to show a spinner, if it is still going. */
    fun slow(): SessionLoad? =
        if (holding && !shown) SessionLoad.Loading(latest.session ?: header, showProgress = true) else null

    /**
     * An event was cached and folded into [next]. While held past the deadline with nothing shown yet, as when the
     * cache took longer to read than the deadline, the first chat there is shows as catching up.
     */
    fun applied(next: SessionScreenState): SessionLoad? {
        latest = next
        return when {
            !holding -> SessionLoad.Ready(next)
            due -> stale()
            else -> null
        }
    }

    /**
     * The confirm at open has not answered in time: show the chat there is, if any, as catching up. Only the first
     * hold has a deadline. A hold again after the chat was drawn keeps that chat on screen, so a deadline left over
     * from the open does nothing then.
     */
    fun deadline(): SessionLoad? {
        if (!holding || shown) return null
        due = true
        return stale()
    }

    private fun stale(): SessionLoad? {
        // An empty fold is no chat: the loading state stays until there is one.
        if (staleShown || latest.lastSeq == 0L) return null
        staleShown = true
        shown = true
        return SessionLoad.Ready(latest, catchingUp = true)
    }

    /** The history is in, or cannot come now: show what there is. */
    fun release(): SessionLoad? {
        if (!holding) return null
        holding = false
        shown = true
        due = false
        staleShown = false
        return SessionLoad.Ready(latest)
    }

    /**
     * Holds again what comes next, as when the session catches up after the app was in the background, so it shows
     * in one state at the next [release]. The view keeps the chat it has until then: nothing is sent now.
     */
    fun rehold() {
        holding = true
        due = false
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
