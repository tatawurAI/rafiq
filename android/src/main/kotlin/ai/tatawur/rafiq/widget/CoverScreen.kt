package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.toListItems
import ai.tatawur.rafiq.data.AppContainer
import ai.tatawur.rafiq.data.RafiqApplication
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The cover-screen widget's state for the whole process: what it shows, when it redraws, and the answers sent
 * from it. One per process, from [of].
 *
 * The widget shows session content only while the phone is unlocked and its screen is on. These keep a locked
 * cover screen to "An agent needs you":
 * - Every render reads the keyguard and whether the screen is on, and a locked phone gets [CoverView.Locked].
 *   A screen that is off counts as locked, so a push in the delay before the phone locks draws nothing.
 * - While the process lives, screen off redraws the widget locked at once, and unlocking redraws the cards
 *   ([start]).
 * - While cards show, an alarm redraws the widget for the current lock state: 20 seconds after the cards
 *   change, then every minute while they stay the same (see [Recheck]). It may wake the phone, and Android
 *   starts the process for it if it stopped meanwhile. A locked render cancels it.
 *
 * What is left is in SECURITY.md: stale cards can show briefly after the phone locks, if Android stopped the
 * process while they showed.
 */
class CoverScreen private constructor(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val keyguard = appContext.getSystemService(KeyguardManager::class.java)
    private val power = appContext.getSystemService(PowerManager::class.java)

    // Your server's newest list from the widget's last fetch, or null when that fetch failed or none ran yet.
    @Volatile private var fetched: List<SessionListItem>? = null

    // The last answer's outcome per session, with when it was sent in milliseconds since the Unix epoch.
    private val notes = ConcurrentHashMap<String, Pair<CoverNote, Long>>()
    private val ids = StableIds()
    private val view = MutableStateFlow<CoverView>(CoverView.Locked(needsYou = false))
    private val rendering = Mutex()
    private var started = false

    /** What the widget draws. It starts locked, so a widget drawn before the first read shows nothing. */
    val shown: StateFlow<CoverView> = view.asStateFlow()

    /** Remembers the last session shown, for unfolding (issue #20). */
    val memory = CoverScreenMemory(appContext)

    /**
     * Starts redrawing the widget when the screen goes off or on, when you unlock, and when the app goes to the
     * background, such as when you close the phone. Called once by push, which every entry point creates.
     *
     * @param foreground true while any of the app's screens is visible.
     */
    fun start(
        foreground: StateFlow<Boolean>,
        scope: CoroutineScope,
    ) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        // System broadcasts only. Registered from the application context, so it lives as long as the process.
        // Each render reads the screen and the lock itself, so the broadcast only says when to look again.
        ContextCompat.registerReceiver(
            appContext,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    scope.launch { refresh(fetch = false) }
                }
            },
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            foreground.drop(1).filter { !it }.collect { refresh(fetch = true) }
        }
    }

    /**
     * Redraws every cover widget from what the phone has, then, when [fetch] is true, asks your server for the
     * newest list and redraws again. A slow server never holds up the first redraw. Does nothing when no cover
     * widget is placed.
     */
    suspend fun refresh(
        fetch: Boolean,
        fromRecheck: Boolean = false,
    ) {
        if (!hasWidgets(appContext)) return
        redraw(fromRecheck)
        if (fetch) {
            fetchLatest()
            redraw()
        }
    }

    /**
     * Works out [shown] from the screen, the lock, the pairing and the sessions. The widget calls it first.
     *
     * @param fromRecheck true when the lock check's alarm asked for this render.
     */
    suspend fun recompute(fromRecheck: Boolean = false) {
        rendering.withLock {
            val screenOff = power?.isInteractive != true
            val locked = screenOff || keyguard == null || keyguard.isKeyguardLocked || keyguard.isDeviceLocked
            val paired = isPaired(container())
            // Unpaired, nothing fetched from the old pairing may show once you pair again.
            if (!paired) fetched = null
            val nowMs = System.currentTimeMillis()
            notes.values.removeAll { (_, atMs) -> nowMs - atMs > NOTE_FOR_MS }
            val current = notes.mapValues { (_, note) -> note.first }
            val next = CoverModel.of(items(paired), locked = locked, paired = paired, notes = current, ids = ids)
            val recheck = Recheck.after(view.value, next, fromRecheck)
            view.value = next
            recheck(appContext, recheck)
            bestEffort { memory.rendered(next, nowMs) }
        }
    }

    /**
     * Denies an approval from its card. Like Deny from a notification, it needs no unlock. The option sent is the
     * approval's own deny option from the sessions the widget shows; anything else sends nothing. It answers and
     * redraws from the phone's copy well inside a broadcast's time, and fetches the newest list afterwards.
     */
    suspend fun deny(action: CoverAction.Deny) {
        bestEffort { memory.tapped(action, System.currentTimeMillis()) }
        val container = container()
        val option = CoverModel.denyOption(items(isPaired(container)), action.sessionId, action.approvalId) ?: return
        val result = withTimeoutOrNull(DENY_BUDGET_MS) { container.push.api.approve(action.approvalId, option) }
        note(action.sessionId, result)
        redraw()
        container.push.scope.launch { refresh(fetch = true) }
    }

    /**
     * Sends a quick reply or a dictated one. Only [CoverGateActivity] and [CoverVoiceActivity] call this, and
     * only after you unlocked the phone.
     */
    suspend fun reply(
        sessionId: String,
        text: String,
    ) {
        val api = container().push.api
        note(sessionId, withTimeoutOrNull(ANSWER_BUDGET_MS) { api.prompt(sessionId, text) })
        refresh(fetch = true)
    }

    private fun note(
        sessionId: String,
        result: CommandResult<*>?,
    ) {
        val note = CoverNote.of(result ?: CommandResult.Offline)
        if (note == null) notes.remove(sessionId) else notes[sessionId] = note to System.currentTimeMillis()
    }

    private suspend fun redraw(fromRecheck: Boolean = false) {
        recompute(fromRecheck)
        bestEffort { CoverWidget().updateAll(appContext) }
    }

    private suspend fun items(paired: Boolean): List<SessionListItem> {
        if (!paired) return emptyList()
        return CoverModel.merge(container().sessions.sessions().first(), fetched)
    }

    private suspend fun fetchLatest() {
        val api = container().push.api
        val result = withTimeoutOrNull(FETCH_BUDGET_MS) { api.summaries() }
        fetched = (result as? CommandResult.Ok)?.value?.toListItems()
    }

    // The container observes the process lifecycle, so it must first be built on the main thread.
    private suspend fun container(): AppContainer =
        withContext(Dispatchers.Main) { (appContext as RafiqApplication).container }

    companion object {
        // Long enough to read on the cover screen; after that the card shows what your server says.
        private const val NOTE_FOR_MS = 60_000L
        private const val FETCH_BUDGET_MS = 4_000L
        private const val ANSWER_BUDGET_MS = 8_000L

        // Deny runs inside Glance's broadcast, which Android gives about ten seconds.
        private const val DENY_BUDGET_MS = 5_000L

        @Volatile private var instance: CoverScreen? = null

        /** The process's one [CoverScreen]. */
        fun of(context: Context): CoverScreen =
            instance ?: synchronized(this) { instance ?: CoverScreen(context).also { instance = it } }

        /**
         * Runs [block] and drops a failure: a full disk or a widget host that is gone must not stop the app.
         * Cancellation still goes through.
         */
        internal suspend fun bestEffort(block: suspend () -> Unit) {
            runCatching { block() }.onFailure { if (it is CancellationException) throw it }
        }
    }
}

private fun isPaired(container: AppContainer): Boolean {
    val connection = container.sessions.connection.value
    return connection != ConnectionState.NotPaired && connection != ConnectionState.Unauthorized
}

private fun hasWidgets(context: Context): Boolean =
    AppWidgetManager
        .getInstance(context)
        .getAppWidgetIds(ComponentName(context, CoverWidgetReceiver::class.java))
        .isNotEmpty()

private fun recheck(
    context: Context,
    recheck: Recheck,
) {
    val alarms = context.getSystemService(AlarmManager::class.java) ?: return
    val pending =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, CoverRecheckReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    when (recheck) {
        // A wake-up alarm that also runs in Doze, so a phone that locked with cards on the cover screen redraws
        // soon even asleep. Inexact, so it needs no exact-alarm permission. Setting it again replaces the last one.
        is Recheck.Arm -> {
            alarms.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + recheck.delayMs,
                pending,
            )
        }

        Recheck.Cancel -> {
            alarms.cancel(pending)
        }

        Recheck.Keep -> {
            Unit
        }
    }
}
