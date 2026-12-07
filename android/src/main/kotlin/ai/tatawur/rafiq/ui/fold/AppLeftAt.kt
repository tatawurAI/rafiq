package ai.tatawur.rafiq.ui.fold

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

// A damaged file reads as empty: the app then does not know when it left, and a fresh cover entry alone decides.
private val Context.unfoldStore by preferencesDataStore(
    name = "unfold",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * When the app last left the main screen, kept on disk. Android often stops the process while a Z Flip is
 * closed, and without this the unfold could not tell what the cover screen showed before you left the app.
 */
class AppLeftAt(
    context: Context,
) {
    private val store = context.applicationContext.unfoldStore

    /** The app left the main screen at [atMs], in milliseconds since the Unix epoch. */
    suspend fun record(atMs: Long) {
        store.edit { it[LEFT_AT_MS] = atMs }
    }

    /** When the app last left the main screen, or null when it never has since install. */
    suspend fun read(): Long? = store.data.first()[LEFT_AT_MS]

    private companion object {
        val LEFT_AT_MS = longPreferencesKey("left_at_ms")
    }
}
