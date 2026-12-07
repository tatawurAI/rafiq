package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.data.RafiqApplication
import ai.tatawur.rafiq.sessions.DictationControl
import ai.tatawur.rafiq.sessions.rememberDictation
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Voice reply from a cover card: on-device dictation, then Send. [CoverGateActivity] opens it only after you
 * unlocked the phone, and it does not show over the lock screen. Nothing is sent until you tap Send.
 * Not exported.
 */
class CoverVoiceActivity : ComponentActivity() {
    private var transcript by mutableStateOf("")
    private var sending by mutableStateOf(false)
    private var label by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val sessionId = intent.getStringExtra(EXTRA_SESSION)
        if (sessionId == null) {
            finish()
            return
        }
        val screen = CoverScreen.of(this)
        // Read afresh: what the widget last drew may be the locked view, which names no session.
        lifecycleScope.launch {
            screen.recompute()
            label =
                (screen.shown.value as? CoverView.Cards)
                    ?.cards
                    ?.firstOrNull { it.sessionId == sessionId }
                    ?.label
                    .orEmpty()
        }
        val scope = (application as RafiqApplication).container.push.scope
        setContent {
            RafiqTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val dictation = rememberDictation { text -> transcript = text }
                    CoverVoiceScreen(
                        label = label,
                        transcript = transcript,
                        dictation = dictation,
                        sending = sending,
                        onSend = {
                            sending = true
                            // Sent in the app's scope, so closing this screen does not stop it. The outcome
                            // shows on the session's card.
                            val text = transcript
                            scope.launch { screen.reply(sessionId, text) }
                            finish()
                        },
                        onCancel = ::finish,
                    )
                }
            }
        }
    }

    companion object {
        private const val EXTRA_SESSION = "session_id"

        /** Opens voice reply for [sessionId]. */
        fun intent(
            context: Context,
            sessionId: String,
        ): Intent = Intent(context, CoverVoiceActivity::class.java).putExtra(EXTRA_SESSION, sessionId)
    }
}

/**
 * The voice reply screen. Stateless, so its states can be previewed.
 *
 * @param dictation the mic, or null when this phone cannot recognise speech on the device.
 */
@Composable
fun CoverVoiceScreen(
    label: String,
    transcript: String,
    dictation: DictationControl?,
    sending: Boolean,
    onSend: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    Column(
        modifier = modifier.fillMaxSize().safeDrawingPadding().padding(spacing.medium),
        verticalArrangement = Arrangement.spacedBy(spacing.medium),
    ) {
        Text(
            stringResource(R.string.cover_voice_title, label),
            style = MaterialTheme.typography.titleMedium,
            color = colors.text,
        )
        val hint =
            when {
                dictation == null -> R.string.cover_voice_unavailable
                dictation.listening -> R.string.cover_voice_listening
                else -> R.string.cover_voice_hint
            }
        Text(
            transcript.ifBlank { stringResource(hint) },
            style = MaterialTheme.typography.bodyLarge,
            color = if (transcript.isBlank()) colors.textMuted else colors.text,
        )
        if (dictation != null) {
            FilledIconButton(
                onClick = dictation.onToggle,
                enabled = !sending,
                modifier = Modifier.size(spacing.largeTouchTarget),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_mic),
                    contentDescription = stringResource(R.string.cover_voice),
                    modifier = Modifier.size(spacing.icon),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(spacing.small)) {
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = spacing.minTouchTarget)) {
                Text(stringResource(R.string.cover_voice_cancel))
            }
            Button(
                onClick = onSend,
                enabled = transcript.isNotBlank() && !sending,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
            ) {
                Text(stringResource(if (sending) R.string.cover_voice_sending else R.string.cover_voice_send))
            }
        }
    }
}

@Preview(name = "Voice reply, empty", widthDp = 352, heightDp = 339)
@Composable
private fun CoverVoiceEmptyPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            CoverVoiceScreen("weather-app", "", DictationControl(listening = false) {}, false, {}, {})
        }
    }
}

@Preview(name = "Voice reply, dictated", widthDp = 352, heightDp = 339)
@Composable
private fun CoverVoiceDictatedPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            CoverVoiceScreen(
                "weather-app",
                "Run the tests again, then open a draft pull request with the fix.",
                DictationControl(listening = false) {},
                false,
                {},
                {},
            )
        }
    }
}

@Preview(name = "Voice reply, no on-device speech", widthDp = 352, heightDp = 339)
@Composable
private fun CoverVoiceUnavailablePreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            CoverVoiceScreen("weather-app", "", null, false, {}, {})
        }
    }
}
