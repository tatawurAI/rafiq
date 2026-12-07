package ai.tatawur.rafiq.ui.components

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.WeakHashMap

/**
 * Keeps the window out of screenshots and the recent-apps thumbnail while this is in the composition. Every
 * screen that shows something secret, such as Terminal or a sign-in page, uses this one helper: it counts its
 * holders per window, so one screen leaving never clears the flag while another still needs it.
 */
@Composable
fun SecureWindow() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.let(SecureWindows::acquire)
        onDispose { window?.let(SecureWindows::release) }
    }
}

/**
 * How many holders want one window secure. It says when the flag must go on (0 to 1) and off (1 to 0), and
 * nothing else, so the rule is testable without a window.
 */
internal class SecureHolds {
    private var count = 0

    /** Adds a holder. True when it is the first, so the flag must be set. */
    fun acquire(): Boolean = count++ == 0

    /** Removes a holder. True when it was the last, so the flag must be cleared. An extra release does nothing. */
    fun release(): Boolean {
        if (count == 0) return false
        count--
        return count == 0
    }
}

// One count per window, held weakly so a destroyed activity's window is not kept. Main thread only, as
// composition is.
private object SecureWindows {
    private val holds = WeakHashMap<Window, SecureHolds>()

    fun acquire(window: Window) {
        if (holds.getOrPut(window, ::SecureHolds).acquire()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(window: Window) {
        if (holds[window]?.release() == true) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
