package ai.tatawur.rafiq.widget

import android.content.Context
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
 */
class CoverScreenMemory(
    context: Context,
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

    internal suspend fun rendered(
        view: CoverView,
        nowMs: Long,
    ) = update { previous -> CoverShown.afterRender(previous, view, nowMs) }

    internal suspend fun tapped(
        action: CoverAction,
        nowMs: Long,
    ) = update { previous -> CoverShown.afterTap(action, nowMs) ?: previous }

    private suspend fun update(next: (CoverShown?) -> CoverShown?) {
        store.edit { prefs ->
            val previous = read(prefs)
            val shown = next(previous)
            if (shown != previous) {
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
        val SESSION = stringPreferencesKey("session_id")
        val AT_MS = longPreferencesKey("at_ms")
        val TAPPED = booleanPreferencesKey("tapped")
    }
}
