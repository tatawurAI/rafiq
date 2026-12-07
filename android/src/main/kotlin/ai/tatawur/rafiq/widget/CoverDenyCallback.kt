package ai.tatawur.rafiq.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback

/** Deny from a card. It runs in the app, needs no unlock, and never sends anything but the deny option. */
class CoverDenyCallback : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val session = parameters[SESSION]
        val approval = parameters[APPROVAL]
        val option = parameters[OPTION]
        if (session != null && approval != null && option != null) {
            CoverScreen.of(context).deny(CoverAction.Deny(session, approval, option))
        }
    }

    companion object {
        val SESSION = ActionParameters.Key<String>("session_id")
        val APPROVAL = ActionParameters.Key<String>("approval_id")
        val OPTION = ActionParameters.Key<String>("option_id")
    }
}
