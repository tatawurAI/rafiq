package ai.tatawur.rafiq.ui.fold

import ai.tatawur.rafiq.widget.CoverMemoryWrite
import ai.tatawur.rafiq.widget.CoverShown
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
         * How long after the cover screen last showed a session unfolding still continues from it. It is sized
         * from how often the cover memory refreshes its time, and a card you acted on holds for the same time
         * (see [CoverShown.afterRender]), so a tap never outlives it.
         */
        const val FRESH_FOR_MS = CoverMemoryWrite.FRESH_FOR_MS

        /**
         * Decides where the app lands when it comes back to the main screen. It never answers anything: an
         * approval on the card is answered only from the session's own buttons, after you see it.
         *
         * The remembered time is when the cover screen last showed the card while the main screen was off, to
         * within [CoverMemoryWrite.REFRESH_EVERY_MS], or when you tapped it.
         *
         * @param nowMs the phone's clock, in milliseconds since the Unix epoch.
         * @param openPending true while a notification's or a card's open request waits to be handled.
         */
        fun decide(
            back: CoverReturn,
            nowMs: Long,
            onScreen: OnScreen,
            openPending: Boolean,
        ): UnfoldLanding {
            val shown = back.shown ?: return Stay(StayReason.NOTHING_SHOWN)
            val away = back.awaySinceMs
            return when {
                openPending || back.explicitOpen -> Stay(StayReason.EXPLICIT_OPEN)

                // A time ahead of now means the clock moved back, so the age is unknown.
                nowMs - shown.atMs !in 0..FRESH_FOR_MS -> Stay(StayReason.STALE)

                // This also means a tap counts as your choice only if it came after you closed the phone.
                away != null && shown.atMs < away -> Stay(StayReason.SHOWN_BEFORE_YOU_LEFT)

                else -> onto(shown.sessionId, freshTap = shown.tapped, onScreen)
            }
        }

        private fun onto(
            target: String,
            freshTap: Boolean,
            onScreen: OnScreen,
        ): UnfoldLanding =
            when (onScreen) {
                OnScreen.SessionList -> Open(target)
                OnScreen.Elsewhere -> Stay(StayReason.CHOSEN_SCREEN)
                is OnScreen.Session -> ontoSession(target, freshTap, onScreen)
            }

        private fun ontoSession(
            target: String,
            freshTap: Boolean,
            onScreen: OnScreen.Session,
        ): UnfoldLanding =
            when {
                onScreen.hasDraft -> Stay(StayReason.DRAFT)

                onScreen.sessionId == target -> Latest(target)

                // Acting on a card after leaving this session is the newer choice. Back returns here.
                freshTap -> Open(target)

                else -> Stay(StayReason.CHOSEN_SCREEN)
            }
    }
}

/**
 * The session [CoverScreenMemory][ai.tatawur.rafiq.widget.CoverScreenMemory] must forget after this landing,
 * or null. An opened session is handed off. Every other decision about a remembered session forgets it too, so
 * an entry declined once is not offered again when Android recreates the activity.
 */
fun UnfoldLanding.forgets(back: CoverReturn): String? =
    when (this) {
        is UnfoldLanding.Open -> sessionId
        is UnfoldLanding.Latest -> sessionId
        is UnfoldLanding.Stay -> back.shown?.sessionId.takeIf { reason != StayReason.NOTHING_SHOWN }
    }

/**
 * The app came back to the main screen.
 *
 * @property shown what the cover screen remembered, read as the app came back.
 * @property awaySinceMs when the app left the main screen before that, or null when that is not known.
 * @property explicitOpen true when a notification or a card's Open asked for a session since the app left, even
 *   if the navigation has already opened it.
 */
data class CoverReturn(
    val shown: CoverShown?,
    val awaySinceMs: Long?,
    val explicitOpen: Boolean = false,
)

/**
 * The main activity's comings and goings, for [UnfoldLanding.decide], kept for the whole process in [shared] so
 * a recreated activity still knows them. The activity calls [left] when it stops and [returned] when it starts,
 * and [openRequested] for every intent it receives. The navigation handles [pending] once a screen is up, then calls
 * [handled].
 */
class CoverReturns {
    private val latest = MutableStateFlow<CoverReturn?>(null)

    @Volatile private var awaySinceMs: Long? = null

    @Volatile private var explicitOpened = false

    /** The return not yet handled, or null. */
    val pending: StateFlow<CoverReturn?> = latest.asStateFlow()

    /** The app left the main screen at [nowMs]. A return not handled by then is dropped. */
    fun left(nowMs: Long) {
        awaySinceMs = nowMs
        explicitOpened = false
        latest.value = null
    }

    /**
     * The app is back on the main screen, and the cover screen remembered [shown].
     *
     * @param storedLeftAtMs when the app last left the main screen as saved on disk, used when this process has
     *   not seen it leave, as after Android stopped the process while the phone was closed.
     */
    fun returned(
        shown: CoverShown?,
        storedLeftAtMs: Long? = null,
    ) {
        latest.value = CoverReturn(shown, awaySinceMs ?: storedLeftAtMs, explicitOpened)
    }

    /**
     * A notification or a card's Open asked for a session. Until the app next leaves the main screen, no return
     * opens anything else, even one read from the cover memory after the request was handled.
     */
    fun explicitOpen() {
        explicitOpened = true
        latest.update { it?.copy(explicitOpen = true) }
    }

    /**
     * An intent reached the main activity, asking to open [sessionId], or null when it asks for none. Only a new
     * request counts: a recreated activity, as after process death, gets its first intent again, and that intent
     * must neither reopen its session nor stop the next unfold from continuing from the cover screen. A new
     * request is marked with [explicitOpen] first, then handed to [open].
     *
     * @param newRequest false when the activity was recreated with the intent it was first started with.
     */
    fun openRequested(
        sessionId: String?,
        newRequest: Boolean,
        open: (String) -> Unit,
    ) {
        if (sessionId == null || !newRequest) return
        explicitOpen()
        open(sessionId)
    }

    /** The navigation acted on [handledReturn], or chose to stay. */
    fun handled(handledReturn: CoverReturn) {
        latest.compareAndSet(handledReturn, null)
    }

    companion object {
        /** The process's one [CoverReturns]. */
        val shared = CoverReturns()
    }
}
