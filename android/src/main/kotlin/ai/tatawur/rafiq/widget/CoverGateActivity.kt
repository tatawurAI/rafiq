package ai.tatawur.rafiq.widget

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
 * Every cover-widget button except Deny comes here first. It draws nothing and never shows over the lock
 * screen. When the phone is locked it asks Android to unlock it, and acts only once you have. That is the
 * widget's version of a notification action's `setAuthenticationRequired(true)`.
 *
 * What it does then:
 * - Approve opens [ApproveActivity], the same screen as the notification's Approve. It shows the whole request
 *   and asks for the approval lock's biometric Keystore key before it answers.
 * - A quick reply is sent, as the notification's Reply sends after an unlock.
 * - Voice opens [CoverVoiceActivity].
 * - Open opens the session in the app. Unlock only redraws the widget, now with the cards.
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
        val container = (application as RafiqApplication).container
        val memory = CoverScreen.of(this).memory
        container.push.scope.launch { memory.tapped(action, System.currentTimeMillis()) }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard != null && !keyguard.isKeyguardLocked) {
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
        if (getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) {
            finish()
            return
        }
        val screen = CoverScreen.of(this)
        val scope = (application as RafiqApplication).container.push.scope
        when (action) {
            CoverAction.Unlock -> scope.launch { screen.refresh(fetch = true) }

            is CoverAction.Open -> startActivity(OpenSessionIntent.create(this, action.sessionId))

            is CoverAction.Approve -> startActivity(ApproveActivity.intent(this, action.approvalId, action.sessionId))

            is CoverAction.QuickReply -> scope.launch { screen.reply(action) }

            is CoverAction.Voice -> startActivity(CoverVoiceActivity.intent(this, action.sessionId))

            // Deny never comes here (see actionOf), and needs no unlock.
            is CoverAction.Deny -> Unit
        }
        finish()
    }

    companion object {
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_SESSION = "session_id"
        private const val EXTRA_APPROVAL = "approval_id"
        private const val EXTRA_TEXT = "text"

        private const val UNLOCK = "unlock"
        private const val OPEN = "open"
        private const val APPROVE = "approve"
        private const val REPLY = "reply"
        private const val VOICE = "voice"

        /** The intent for [action]. Deny has none: it runs in place, without an unlock. */
        fun intent(
            context: Context,
            action: CoverAction,
        ): Intent {
            val intent = Intent(context, CoverGateActivity::class.java)
            val kind =
                when (action) {
                    CoverAction.Unlock -> {
                        UNLOCK
                    }

                    is CoverAction.Open -> {
                        OPEN
                    }

                    is CoverAction.Approve -> {
                        intent.putExtra(EXTRA_APPROVAL, action.approvalId)
                        APPROVE
                    }

                    is CoverAction.QuickReply -> {
                        intent.putExtra(EXTRA_TEXT, action.text)
                        REPLY
                    }

                    is CoverAction.Voice -> {
                        VOICE
                    }

                    is CoverAction.Deny -> {
                        throw IllegalArgumentException("Deny runs in place and needs no launch")
                    }
                }
            action.session?.let { intent.putExtra(EXTRA_SESSION, it) }
            // One PendingIntent per button: the identifier keeps one from replacing another's extras.
            val identity = listOfNotNull(kind, action.session, (action as? CoverAction.QuickReply)?.text)
            return intent
                .putExtra(EXTRA_KIND, kind)
                .setIdentifier(identity.joinToString("/"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }

        private fun actionOf(intent: Intent?): CoverAction? {
            val session = intent?.getStringExtra(EXTRA_SESSION)
            return when (intent?.getStringExtra(EXTRA_KIND)) {
                UNLOCK -> {
                    CoverAction.Unlock
                }

                OPEN -> {
                    session?.let(CoverAction::Open)
                }

                APPROVE -> {
                    intent.getStringExtra(EXTRA_APPROVAL)?.let { id ->
                        session?.let { CoverAction.Approve(it, id) }
                    }
                }

                REPLY -> {
                    intent.getStringExtra(EXTRA_TEXT)?.let { text ->
                        session?.let { CoverAction.QuickReply(it, text) }
                    }
                }

                VOICE -> {
                    session?.let(CoverAction::Voice)
                }

                else -> {
                    null
                }
            }
        }
    }
}
