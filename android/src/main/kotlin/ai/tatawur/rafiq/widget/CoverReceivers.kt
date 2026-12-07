package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.data.RafiqApplication
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import kotlinx.coroutines.launch

/**
 * Where Android sends the cover widget's updates. Exported, as every widget provider must be, so any app can
 * send it a broadcast: it passes on only the widget broadcasts Android itself sends (see [WidgetBroadcasts]).
 */
class CoverWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CoverWidget()

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (!WidgetBroadcasts.accepts(intent.action)) return
        // Builds the app's container here, on the main thread, as it requires. Building it also starts push,
        // which starts the cover screen's lock watcher.
        (context.applicationContext as RafiqApplication).container
        super.onReceive(context, intent)
    }
}

/**
 * The broadcasts [CoverWidgetReceiver] hands to Glance: the widget lifecycle Android sends. Glance's receiver
 * also takes its own actions, such as running a callback or a debug update, and throws on the main thread when
 * another app sends one with missing extras. Those are dropped here, so another app cannot crash Rafiq.
 */
internal object WidgetBroadcasts {
    private val accepted =
        setOf(
            AppWidgetManager.ACTION_APPWIDGET_UPDATE,
            AppWidgetManager.ACTION_APPWIDGET_DELETED,
            AppWidgetManager.ACTION_APPWIDGET_ENABLED,
            AppWidgetManager.ACTION_APPWIDGET_DISABLED,
            AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED,
            AppWidgetManager.ACTION_APPWIDGET_RESTORED,
        )

    /** True when [action] is one Android sends to a widget provider. */
    fun accepts(action: String?): Boolean = action in accepted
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
                CoverScreen.of(context).refresh(fetch = false, fromRecheck = true)
            } finally {
                pending.finish()
            }
        }
    }
}
