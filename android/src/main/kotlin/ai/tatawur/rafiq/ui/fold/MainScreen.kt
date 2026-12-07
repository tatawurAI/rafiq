package ai.tatawur.rafiq.ui.fold

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

/**
 * A check of whether the phone's main screen is off or dozing, as while a Z Flip is closed. On a Z Flip the main
 * screen is the default display, and the cover screen is another one.
 */
fun mainScreenOffProbe(context: Context): () -> Boolean {
    val displays = context.applicationContext.getSystemService(DisplayManager::class.java)
    return {
        when (displays?.getDisplay(Display.DEFAULT_DISPLAY)?.state) {
            Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> true
            else -> false
        }
    }
}
