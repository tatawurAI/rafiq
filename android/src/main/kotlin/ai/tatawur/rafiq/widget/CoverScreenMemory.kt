package ai.tatawur.rafiq.widget

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

// A damaged file reads as empty: the cover screen then has shown nothing, and unfolding opens the usual screen.
private val Context.coverScreenStore by preferencesDataStore(
    name = "cover_screen",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The last session the cover-screen widget showed, kept in the `cover_screen` preferences file so it outlives
 * the process. Unfolding the phone opens it (issue #20).
 *
 * It holds a session id and a time only, never a title or text, because it is written while the phone may be
 * locked. The widget writes it after each unlocked render (the top card) and when you act on a card (that
 * card, which stays the answer while the cover screen still shows it). See [CoverShown.afterRender].
 *
 * Both are written only while the main screen is off. The widget also redraws while the phone is open, after a
 * push, an unlock or the app going to the background, and nobody sees the cover screen then. Recording those
 * would make an unfold hours after you last looked at the cover screen look fresh.
 *
 * @param mainScreenOff true while the phone's main screen is off, as when a Z Flip is closed.
 */
class CoverScreenMemory(
    context: Context,
    private val mainScreenOff: () -> Boolean = defaultDisplayOff(context.applicationContext),
) {
    private val store = context.applicationContext.coverScreenStore

    /** The last session the cover screen showed, or null when it has shown none or it was [handedOff]. */
    val lastShown: Flow<CoverShown?> = store.data.map(::read)

    /** [lastShown] now. */
    suspend fun current(): CoverShown? = lastShown.first()

    /**
     * The app opened [sessionId] because you unfolded the phone. Forgets it, so the next unfold does not open
     * it again unless the cover screen shows it again. Does nothing when the cover screen has moved on.
     */
    suspend fun handedOff(sessionId: String) {
        store.edit { prefs -> if (prefs[SESSION] == sessionId) prefs.clear() }
    }

    // A render while the same card stays on top only moves the time. That is not written, so a cover screen
    // that redraws every few seconds does not write to disk each time; the time is that of the last change.
    internal suspend fun rendered(
        view: CoverView,
        nowMs: Long,
    ) = update(writeTimeOnly = false) { previous -> CoverShown.afterRender(previous, view, nowMs) }

    internal suspend fun tapped(
        action: CoverAction,
        nowMs: Long,
    ) = update(writeTimeOnly = true) { previous -> CoverShown.afterTap(action, nowMs) ?: previous }

    private suspend fun update(
        writeTimeOnly: Boolean,
        next: (CoverShown?) -> CoverShown?,
    ) {
        if (!mainScreenOff()) return
        store.edit { prefs ->
            val previous = read(prefs)
            val shown = next(previous)
            val timeOnly = shown != null && previous != null && shown.copy(atMs = previous.atMs) == previous
            if (shown != previous && (writeTimeOnly || !timeOnly)) {
                if (shown == null) {
                    prefs.clear()
                } else {
                    prefs[SESSION] = shown.sessionId
                    prefs[AT_MS] = shown.atMs
                    prefs[TAPPED] = shown.tapped
                }
            }
        }
    }

    private fun read(prefs: Preferences): CoverShown? {
        val session = prefs[SESSION] ?: return null
        return CoverShown(session, prefs[AT_MS] ?: 0L, prefs[TAPPED] ?: false)
    }

    private companion object {
        // A Z Flip's main screen is the default display, and it is off or dozing while the phone is closed.
        fun defaultDisplayOff(context: Context): () -> Boolean {
            val displays = context.getSystemService(DisplayManager::class.java)
            return {
                when (displays?.getDisplay(Display.DEFAULT_DISPLAY)?.state) {
                    Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> true
                    else -> false
                }
            }
        }

        val SESSION = stringPreferencesKey("session_id")
        val AT_MS = longPreferencesKey("at_ms")
        val TAPPED = booleanPreferencesKey("tapped")
    }
}
