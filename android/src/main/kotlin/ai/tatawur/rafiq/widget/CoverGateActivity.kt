package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.MainActivity
import ai.tatawur.rafiq.approve.ApproveActivity
import ai.tatawur.rafiq.data.RafiqApplication
import ai.tatawur.rafiq.push.OpenSessionIntent
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import kotlinx.coroutines.launch

/**
 * Every cover-widget button whose [CoverRoute] needs an unlock comes here first: all but Deny. It draws
 * nothing and never shows over the lock screen. When the phone is locked it asks Android to unlock it, and acts
 * only once you have. That is the widget's version of a notification action's `setAuthenticationRequired(true)`.
 *
 * What it does then:
 * - Approve opens [ApproveActivity], the same screen as the notification's Approve. It shows the whole request
 *   and asks for the approval lock's biometric Keystore key before it answers.
 * - A quick reply is sent, as the notification's Reply sends after an unlock.
 * - Voice opens [CoverVoiceActivity].
 * - Open opens the session in the app, and the unpaired widget opens the app. Unlock only redraws the widget,
 *   now with the cards.
 *
 * It acts on [CoverAction.route] alone, the same table the widget's buttons and the tests use, and counts the
 * tap for unfold continuity only when it acts (see [CoverGate]).
 *
 * Not exported: only the widget's own PendingIntents start it.
 */
class CoverGateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = actionOf(intent)
        if (action == null || savedInstanceState != null) {
            finish()
            return
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!action.route.needsUnlock || (keyguard != null && !keyguard.isKeyguardLocked)) {
            run(action)
            return
        }
        // This activity does not show when locked, so Android shows the unlock and resumes it after.
        keyguard?.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = run(action)

                override fun onDismissCancelled() = finish()

                override fun onDismissError() = finish()
            },
        ) ?: finish()
    }

    private fun run(action: CoverAction) {
        // Checked again here: a callback is no reason to act on a phone that still needs its PIN.
        val locked = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false
        CoverGate.act(action, locked, recordTap = ::recordTap, go = ::go)
        finish()
    }

    // On the push scope, which lives as long as the process, so the write outlives this activity.
    private fun recordTap(action: CoverAction) {
        val memory = CoverScreen.of(this).memory
        val nowMs = System.currentTimeMillis()
        (application as RafiqApplication).container.push.scope.launch {
            CoverScreen.bestEffort { memory.tapped(action, nowMs) }
        }
    }

    private fun go(action: CoverAction) {
        val screen = CoverScreen.of(this)
        val scope = (application as RafiqApplication).container.push.scope
        val session = action.session
        val approval = action.approval
        when (action.route) {
            // Never here: the widget runs it in place (see CoverDenyCallback).
            CoverRoute.DENY_IN_PLACE -> {
                Unit
            }

            CoverRoute.APPROVE_SCREEN -> {
                if (session != null && approval != null) {
                    startActivity(ApproveActivity.intent(this, approval, session))
                }
            }

            CoverRoute.SEND_PROMPT -> {
                (action as? CoverAction.QuickReply)?.let { quick ->
                    val text = getString(replyText(quick.reply))
                    scope.launch { screen.reply(quick.sessionId, text) }
                }
            }

            CoverRoute.VOICE_SCREEN -> {
                session?.let { startActivity(CoverVoiceActivity.intent(this, it)) }
            }

            CoverRoute.OPEN_SESSION -> {
                session?.let { startActivity(OpenSessionIntent.create(this, it)) }
            }

            CoverRoute.OPEN_APP -> {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }

            CoverRoute.REDRAW -> {
                scope.launch { screen.refresh(fetch = true) }
            }
        }
    }

    companion object {
        private const val EXTRA_ROUTE = "route"
        private const val EXTRA_SESSION = "session_id"
        private const val EXTRA_APPROVAL = "approval_id"
        private const val EXTRA_REPLY = "reply"

        /** The intent for [action]. A route that needs no unlock has none: it runs in place. */
        fun intent(
            context: Context,
            action: CoverAction,
        ): Intent {
            require(action.route.needsUnlock) { "${action.route} runs in place and needs no launch" }
            val reply = (action as? CoverAction.QuickReply)?.reply?.name
            val intent =
                Intent(context, CoverGateActivity::class.java)
                    .putExtra(EXTRA_ROUTE, action.route.name)
                    .putExtra(EXTRA_SESSION, action.session)
                    .putExtra(EXTRA_APPROVAL, action.approval)
                    .putExtra(EXTRA_REPLY, reply)
            // One PendingIntent per button: the identifier keeps one from replacing another's extras.
            val identity = listOfNotNull(action.route.name, action.session, action.approval, reply)
            return intent
                .setIdentifier(identity.joinToString("/"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }

        private fun actionOf(intent: Intent?): CoverAction? {
            val route = CoverRoute.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_ROUTE) }
            val session = intent?.getStringExtra(EXTRA_SESSION)
            val approval = intent?.getStringExtra(EXTRA_APPROVAL)
            val reply = CoverReply.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_REPLY) }
            return when (route) {
                CoverRoute.REDRAW -> {
                    CoverAction.Unlock
                }

                CoverRoute.OPEN_APP -> {
                    CoverAction.OpenApp
                }

                CoverRoute.OPEN_SESSION -> {
                    session?.let(CoverAction::Open)
                }

                CoverRoute.APPROVE_SCREEN -> {
                    if (session != null &&
                        approval != null
                    ) {
                        CoverAction.Approve(session, approval)
                    } else {
                        null
                    }
                }

                CoverRoute.SEND_PROMPT -> {
                    if (session != null &&
                        reply != null
                    ) {
                        CoverAction.QuickReply(session, reply)
                    } else {
                        null
                    }
                }

                CoverRoute.VOICE_SCREEN -> {
                    session?.let(CoverAction::Voice)
                }

                // Deny is never launched; a forged one is ignored.
                CoverRoute.DENY_IN_PLACE, null -> {
                    null
                }
            }
        }
    }
}
