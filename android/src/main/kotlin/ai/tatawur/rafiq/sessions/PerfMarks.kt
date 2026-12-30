package ai.tatawur.rafiq.sessions

import android.util.Log

/**
 * Timing marks for measuring how long a chat takes to open, read from logcat by the performance scripts. Each
 * line carries only its name, never a session id or anything from the chat, and shows in release builds too, since the
 * benchmark build is one.
 */
internal object PerfMarks {
    private const val TAG = "RafiqPerf"

    // True from an open until the chat first settles at its end, so each open logs one settle.
    @Volatile private var opening = false

    /** True while the chat of the last open has not settled yet. */
    val awaitingSettle: Boolean get() = opening

    /** The session screen opened a session. */
    fun opened() {
        opening = true
        Log.i(TAG, "chat_open")
    }

    /** The chat shows rows and sits at its end. Logs once per open. */
    fun settled() {
        if (!opening) return
        opening = false
        Log.i(TAG, "chat_settled")
    }
}
