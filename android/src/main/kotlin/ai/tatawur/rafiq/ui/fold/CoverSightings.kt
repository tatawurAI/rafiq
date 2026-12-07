package ai.tatawur.rafiq.ui.fold

import ai.tatawur.rafiq.widget.CoverView
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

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

/**
 * When the cover screen last showed cards while the main screen was off, for this process only. The cover
 * memory keeps its time while the same card stays on top, so this is what says you were looking at the cover
 * screen just now. It is lost with the process, and [UnfoldLanding.decide] then goes by the memory alone.
 */
class CoverSightings internal constructor(
    private val mainScreenOff: () -> Boolean,
    private val nowMs: () -> Long,
) {
    @Volatile private var started = false

    /** The last sighting in milliseconds since the Unix epoch, or null when there was none. */
    @Volatile var lastAtMs: Long? = null
        private set

    /** Follows what the cover widget draws, for as long as [scope] lives. Only the first call does anything. */
    fun start(
        views: Flow<CoverView>,
        scope: CoroutineScope,
    ) {
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            views.collect { view -> if (view is CoverView.Cards && mainScreenOff()) lastAtMs = nowMs() }
        }
    }

    companion object {
        @Volatile private var instance: CoverSightings? = null

        /** The process's one [CoverSightings]. */
        fun of(context: Context): CoverSightings =
            instance ?: synchronized(this) {
                instance
                    ?: CoverSightings(mainScreenOffProbe(context), System::currentTimeMillis).also { instance = it }
            }
    }
}
