package ai.tatawur.rafiq.ui.fold

import ai.tatawur.rafiq.widget.CoverShown
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Unfold continuity (issue #20), free of Android so it runs in JVM tests. The app comes back to the main
// screen, and this decides whether it opens the session the cover screen showed, and how.

/** What the main screen shows when the app comes back to it. */
sealed interface OnScreen {
    /** The session list, where nothing you chose or typed is lost by opening a session. */
    data object SessionList : OnScreen

    /**
     * One session's screen.
     *
     * @property hasDraft true when its composer holds text you have not sent.
     */
    data class Session(
        val sessionId: String,
        val hasDraft: Boolean,
    ) : OnScreen

    /** Any other screen: Settings, a new session, hook setup or pairing. You went there on purpose. */
    data object Elsewhere : OnScreen
}

/** Why the app stays where it is. */
enum class StayReason {
    /** The cover screen has shown no session since the last hand-off. */
    NOTHING_SHOWN,

    /** A notification or a card's Open asked for a session, and that request wins. */
    EXPLICIT_OPEN,

    /** The cover screen showed it too long ago to be what you were looking at. */
    STALE,

    /** The cover screen showed it before the app last left the main screen, so you have seen the app since. */
    SHOWN_BEFORE_YOU_LEFT,

    /** You have unsent text in a composer. */
    DRAFT,

    /** You are on a screen you chose, and only glanced at the cover screen. */
    CHOSEN_SCREEN,
}

/** What the app does when it comes back to the main screen. */
sealed interface UnfoldLanding {
    /** Leave the screen as it is. */
    data class Stay(
        val reason: StayReason,
    ) : UnfoldLanding

    /** Open [sessionId] as a notification tap would, at its latest event. */
    data class Open(
        val sessionId: String,
    ) : UnfoldLanding

    /** [sessionId] is already on screen: scroll its timeline to the latest event. */
    data class Latest(
        val sessionId: String,
    ) : UnfoldLanding

    companion object {
        /**
         * How long after the cover screen last showed a session unfolding still continues from it. The cover
         * widget redraws at least once a minute while it shows cards, so this allows one missed redraw.
         */
        const val FRESH_FOR_MS = 120_000L

        /**
         * Decides where the app lands when it comes back to the main screen. It never answers anything: an
         * approval on the card is answered only from the session's own buttons, after you see it.
         *
         * @param shown what the cover screen last showed while the main screen was off, or null.
         * @param nowMs the phone's clock, in milliseconds since the Unix epoch.
         * @param awaySinceMs when the app last left the main screen, or null when this process has not shown
         *   it before, as after Android stopped the process while the phone was closed.
         * @param openPending true while a notification's or a card's open request waits to be handled.
         */
        fun decide(
            shown: CoverShown?,
            nowMs: Long,
            awaySinceMs: Long?,
            onScreen: OnScreen,
            openPending: Boolean,
        ): UnfoldLanding =
            when {
                shown == null -> Stay(StayReason.NOTHING_SHOWN)

                openPending -> Stay(StayReason.EXPLICIT_OPEN)

                // A time ahead of now means the clock moved back, so the age is unknown.
                nowMs - shown.atMs !in 0..FRESH_FOR_MS -> Stay(StayReason.STALE)

                awaySinceMs != null && shown.atMs < awaySinceMs -> Stay(StayReason.SHOWN_BEFORE_YOU_LEFT)

                else -> onto(shown, onScreen)
            }

        private fun onto(
            shown: CoverShown,
            onScreen: OnScreen,
        ): UnfoldLanding =
            when (onScreen) {
                OnScreen.SessionList -> Open(shown.sessionId)
                OnScreen.Elsewhere -> Stay(StayReason.CHOSEN_SCREEN)
                is OnScreen.Session -> ontoSession(shown, onScreen)
            }

        private fun ontoSession(
            shown: CoverShown,
            onScreen: OnScreen.Session,
        ): UnfoldLanding =
            when {
                onScreen.hasDraft -> Stay(StayReason.DRAFT)

                onScreen.sessionId == shown.sessionId -> Latest(shown.sessionId)

                // Acting on a card after leaving this session is the newer choice. Back returns here.
                shown.tapped -> Open(shown.sessionId)

                else -> Stay(StayReason.CHOSEN_SCREEN)
            }
    }
}

/**
 * The app came back to the main screen.
 *
 * @property shown what the cover screen showed, read as the app came back.
 * @property awaySinceMs when the app left the main screen before that, or null when this process had not shown
 *   it.
 */
data class CoverReturn(
    val shown: CoverShown?,
    val awaySinceMs: Long?,
)

/**
 * The main activity's comings and goings, for [UnfoldLanding.decide]. The activity calls [left] when it stops
 * and [returned] when it starts. The navigation handles [pending] once a screen is up, then calls [handled].
 */
class CoverReturns {
    private val latest = MutableStateFlow<CoverReturn?>(null)

    @Volatile private var awaySinceMs: Long? = null

    /** The return not yet handled, or null. */
    val pending: StateFlow<CoverReturn?> = latest.asStateFlow()

    /** The app left the main screen at [nowMs]. A return not handled by then is dropped. */
    fun left(nowMs: Long) {
        awaySinceMs = nowMs
        latest.value = null
    }

    /** The app is back on the main screen, and the cover screen last showed [shown]. */
    fun returned(shown: CoverShown?) {
        latest.value = CoverReturn(shown, awaySinceMs)
    }

    /** The navigation acted on [handledReturn], or chose to stay. */
    fun handled(handledReturn: CoverReturn) {
        latest.compareAndSet(handledReturn, null)
    }
}
