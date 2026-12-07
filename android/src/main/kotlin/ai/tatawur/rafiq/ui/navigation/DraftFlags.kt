package ai.tatawur.rafiq.ui.navigation

import ai.tatawur.rafiq.ui.fold.OnScreen

/**
 * Unsent text per back stack entry, for unfold continuity, so two screens of one session never share a flag.
 * The navigation reports each session screen's draft and forgets an entry once it is popped and destroyed.
 */
internal class DraftFlags {
    private val byEntry = HashMap<String, Boolean>()

    /**
     * Records whether the screen of back stack entry [entryId] holds unsent text.
     *
     * @return true the first time [entryId] reports, so the caller watches for the entry's end only once.
     */
    fun report(
        entryId: String,
        hasDraft: Boolean,
    ): Boolean {
        val first = !byEntry.containsKey(entryId)
        byEntry[entryId] = hasDraft
        return first
    }

    /** Back stack entry [entryId] was destroyed. */
    fun forget(entryId: String) {
        byEntry.remove(entryId)
    }

    /** True when back stack entry [entryId] last reported unsent text. */
    fun hasDraft(entryId: String): Boolean = byEntry[entryId] == true
}

/**
 * What the main screen shows, for [ai.tatawur.rafiq.ui.fold.UnfoldLanding.decide], or null while pairing
 * shows. Pairing can show for a moment on a cold start, before the redirect, so a landing waits for the next
 * screen.
 *
 * @param route the current destination's route pattern, one of [Routes].
 * @param sessionId the session the destination shows, or null when it shows none.
 */
internal fun onScreen(
    route: String?,
    sessionId: String?,
    entryId: String,
    drafts: DraftFlags,
): OnScreen? =
    when {
        route == Routes.PAIRING -> null
        route == Routes.SESSIONS -> OnScreen.SessionList
        route == Routes.SESSION && sessionId != null -> OnScreen.Session(sessionId, drafts.hasDraft(entryId))
        else -> OnScreen.Elsewhere
    }
