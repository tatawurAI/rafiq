package ai.tatawur.rafiq

import ai.tatawur.rafiq.data.RafiqApplication
import ai.tatawur.rafiq.pairing.PairingLinkInbox
import ai.tatawur.rafiq.pairing.PairingScreen
import ai.tatawur.rafiq.push.OpenSessionIntent
import ai.tatawur.rafiq.push.PushSettingsRoute
import ai.tatawur.rafiq.settings.SettingsRoute
import ai.tatawur.rafiq.terminal.MultiTouchGate
import ai.tatawur.rafiq.ui.fold.AppLeftAt
import ai.tatawur.rafiq.ui.fold.CoverReturn
import ai.tatawur.rafiq.ui.fold.CoverReturns
import ai.tatawur.rafiq.ui.fold.LocalHinge
import ai.tatawur.rafiq.ui.fold.rememberHinge
import ai.tatawur.rafiq.ui.navigation.RafiqNavHost
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.widget.CoverScreen
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/** The app's single activity. It hosts the Compose UI and draws behind the system bars. */
class MainActivity : ComponentActivity() {
    // A rafiq://pair link from a QR code scanned in another app, or a tapped link (ADR 0014).
    private val pairingLinks by lazy { PairingLinkInbox((application as RafiqApplication).container.pairing) }

    // Unfold continuity (issue #20): each time the activity starts, the session the cover screen showed. Kept for
    // the process, and its leaving time on disk, so a recreated activity still knows when the app left.
    private val coverReturns = CoverReturns.shared
    private val appLeftAt by lazy { AppLeftAt(this) }

    // Terminal takes one finger at a time, so the emulator's pinch zoom never starts.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        MultiTouchGate.blocks(event) || super.dispatchTouchEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is dark only, so the system bars always get light icons, whatever the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // The screens see only the repository interfaces from :client.
        val container = (application as RafiqApplication).container
        val sessions = sessionsForLaunch(intent, container.sessions)
        // Push: a notification tap that started the app opens its session.
        OpenSessionIntent.sessionOf(intent)?.let(container.push::open)
        // A recreated activity gets its first intent again, which is no new request.
        if (savedInstanceState == null && OpenSessionIntent.sessionOf(intent) != null) coverReturns.explicitOpen()
        // Only a fresh launch: a recreated activity must not pair again with the link it was first opened with.
        if (savedInstanceState == null) pairingLinks.accept(intent, this)
        watchCoverReturns()
        setContent {
            // Folding is handled as a configuration change (see the manifest), so the hinge updates
            // in place and the screens keep their scroll position.
            CompositionLocalProvider(LocalHinge provides rememberHinge(this)) {
                RafiqTheme {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        RafiqNavHost(
                            sessions = sessions,
                            pairing = { onPaired ->
                                val link by pairingLinks.link.collectAsState()
                                PairingScreen(
                                    container.pairing,
                                    onPaired,
                                    incomingLink = link,
                                    onLinkUsed = pairingLinks::used,
                                )
                            },
                            onPairAgain = { lifecycleScope.launch { container.pairing.unpair() } },
                            terminal = container.terminal,
                            approvals = container.approvals,
                            bridgeUrl = {
                                container.pairing.server.value
                                    ?.baseUrl
                            },
                            settings = { onBack ->
                                // The activity's scope: Settings closes as soon as the phone is unpaired.
                                SettingsRoute(
                                    container.security,
                                    onBack,
                                    onUnpair = { lifecycleScope.launch { container.pairing.unpair() } },
                                    approvalUnlock = container.approvals.unlock,
                                    notifications = { PushSettingsRoute(container.push) },
                                )
                            },
                            // Push: open the session a notification names; tell push which session is on screen.
                            openRequest = container.push.openRequest,
                            onOpened = { id ->
                                container.push.opened(id)
                                coverReturns.explicitOpen()
                            },
                            onSessionShown = container.push::sessionShown,
                            coverReturn = coverReturns.pending,
                            onCoverReturnHandled = ::coverReturnHandled,
                            files = container.files,
                        )
                    }
                }
            }
        }
    }

    // Started is when the main screen shows the app again, as after unfolding. On a Z Flip the activity stops
    // when the phone closes, because the main screen turns off. The memory is read after the unlock, and the
    // widget's redraw on that unlock does not change it, because the main screen is on by then.
    private fun watchCoverReturns() {
        val memory = CoverScreen.of(this).memory
        // The push scope lives as long as the process, so the write finishes even if the activity is destroyed.
        val processScope = (application as RafiqApplication).container.push.scope
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    val nowMs = System.currentTimeMillis()
                    coverReturns.left(nowMs)
                    processScope.launch { appLeftAt.record(nowMs) }
                }
            },
        )
        lifecycleScope.launch {
            // Cancelled on stop, so a slow read never reports a return after the app left again.
            repeatOnLifecycle(Lifecycle.State.STARTED) { coverReturns.returned(memory.current(), appLeftAt.read()) }
        }
    }

    private fun coverReturnHandled(
        handled: CoverReturn,
        forgetSessionId: String?,
    ) {
        coverReturns.handled(handled)
        if (forgetSessionId != null) {
            val scope = (application as RafiqApplication).container.push.scope
            scope.launch { CoverScreen.of(this@MainActivity).memory.handedOff(forgetSessionId) }
        }
    }

    // Push: a notification tap while the app is open (singleTop) opens its session.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        OpenSessionIntent.sessionOf(intent)?.let { id ->
            coverReturns.explicitOpen()
            (application as RafiqApplication).container.push.open(id)
        }
        pairingLinks.accept(intent, this)
    }
}
