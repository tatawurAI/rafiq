package ai.tatawur.rafiq.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback

/**
 * Deny from a card. It runs in the app and needs no unlock. Glance fills a list button's extras into a mutable
 * PendingIntent, so the widget host could rewrite them: the callback therefore takes only which approval is
 * meant, and [CoverScreen.deny] finds that approval's own deny option, or sends nothing.
 */
class CoverDenyCallback : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val session = parameters[SESSION]
        val approval = parameters[APPROVAL]
        if (session != null && approval != null) CoverScreen.of(context).deny(CoverAction.Deny(session, approval))
    }

    companion object {
        val SESSION = ActionParameters.Key<String>("session_id")
        val APPROVAL = ActionParameters.Key<String>("approval_id")
    }
}
