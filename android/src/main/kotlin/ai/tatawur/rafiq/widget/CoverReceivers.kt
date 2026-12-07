package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.data.RafiqApplication
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import kotlinx.coroutines.launch

/** Where Android sends the cover widget's updates. Exported, as every widget provider must be. */
class CoverWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CoverWidget()

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        // Builds the app's container here, on the main thread, as it requires. Building it also starts push,
        // which starts the cover screen's lock watcher.
        (context.applicationContext as RafiqApplication).container
        super.onReceive(context, intent)
    }
}

/**
 * The redraw a render with cards schedules (see [CoverScreen]). Not exported: only the app's own alarm
 * reaches it, and all it does is draw the widget again for the current lock state.
 */
class CoverRecheckReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val scope = (context.applicationContext as RafiqApplication).container.push.scope
        val pending = goAsync()
        scope.launch {
            try {
                CoverScreen.of(context).refresh(fetch = false)
            } finally {
                pending.finish()
            }
        }
    }
}
