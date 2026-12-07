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
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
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
 * The widget shows session content only while the phone is unlocked. Three things keep a locked cover screen
 * to "An agent needs you":
 * - Every render reads the keyguard, and a locked phone gets [CoverView.Locked].
 * - While the process lives, screen off redraws the widget locked at once, before the phone locks, and
 *   unlocking redraws it with the cards ([start]).
 * - A render that shows cards also sets an alarm that redraws the widget a minute later, and wakes the process
 *   to do it if Android stopped it meanwhile. It is not a wake-up alarm, so on a sleeping phone it runs when
 *   the screen next comes on.
 */
class CoverScreen private constructor(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val keyguard = appContext.getSystemService(KeyguardManager::class.java)

    // Screen off: draw locked even before the keyguard locks, as it may only lock after a delay.
    @Volatile private var screenOff = false

    // Your server's newest list as the widget last fetched it. The app's cache may be older or newer.
    @Volatile private var fetched: List<SessionListItem> = emptyList()

    // The last answer's outcome per session, with when it was sent in milliseconds since the Unix epoch.
    private val notes = ConcurrentHashMap<String, Pair<CoverNote, Long>>()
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
        ContextCompat.registerReceiver(
            appContext,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    screenOff = intent.action == Intent.ACTION_SCREEN_OFF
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
     * Reads the state again and redraws every cover widget. Does nothing when none is placed.
     *
     * @param fetch true to ask your server for the newest list first, as after a push.
     */
    suspend fun refresh(fetch: Boolean) {
        if (!hasWidgets()) return
        if (fetch) fetchLatest()
        recompute()
        CoverWidget().updateAll(appContext)
    }

    /** Works out [shown] from the lock, the pairing and the sessions. The widget calls it before it draws. */
    suspend fun recompute() {
        rendering.withLock {
            val container = container()
            val locked = screenOff || keyguard == null || keyguard.isKeyguardLocked || keyguard.isDeviceLocked
            val connection = container.sessions.connection.value
            val paired = connection != ConnectionState.NotPaired && connection != ConnectionState.Unauthorized
            // Unpaired, nothing fetched from the old pairing may show once you pair again.
            if (!paired) fetched = emptyList()
            val cached = if (paired) container.sessions.sessions().first() else emptyList()
            val items = CoverModel.merge(cached, fetched)
            val nowMs = System.currentTimeMillis()
            notes.values.removeAll { (_, atMs) -> nowMs - atMs > NOTE_FOR_MS }
            val current = notes.mapValues { (_, note) -> note.first }
            val next = CoverModel.of(items, locked = locked, paired = paired, notes = current)
            view.value = next
            memory.rendered(next, nowMs)
            if (next is CoverView.Cards) scheduleRecheck()
        }
    }

    /** Denies an approval from its card. Like Deny from a notification, it needs no unlock. */
    suspend fun deny(action: CoverAction.Deny) {
        memory.tapped(action, System.currentTimeMillis())
        val api = container().push.api
        answered(
            action.sessionId,
            withTimeoutOrNull(ANSWER_BUDGET_MS) { api.approve(action.approvalId, action.optionId) },
        )
    }

    /**
     * Sends a quick reply or a dictated one. Only [CoverGateActivity] and [CoverVoiceActivity] call this, and
     * only after you unlocked the phone.
     */
    suspend fun reply(action: CoverAction.QuickReply) {
        val api = container().push.api
        answered(action.sessionId, withTimeoutOrNull(ANSWER_BUDGET_MS) { api.prompt(action.sessionId, action.text) })
    }

    private suspend fun answered(
        sessionId: String,
        result: CommandResult<*>?,
    ) {
        val note = CoverNote.of(result ?: CommandResult.Offline)
        if (note == null) notes.remove(sessionId) else notes[sessionId] = note to System.currentTimeMillis()
        refresh(fetch = true)
    }

    private suspend fun fetchLatest() {
        val api = container().push.api
        val result = withTimeoutOrNull(FETCH_BUDGET_MS) { api.summaries() }
        if (result is CommandResult.Ok) {
            fetched = result.value.toListItems()
        }
    }

    private fun hasWidgets(): Boolean =
        AppWidgetManager
            .getInstance(appContext)
            .getAppWidgetIds(ComponentName(appContext, CoverWidgetReceiver::class.java))
            .isNotEmpty()

    private fun scheduleRecheck() {
        val alarms = appContext.getSystemService(AlarmManager::class.java) ?: return
        val recheck =
            PendingIntent.getBroadcast(
                appContext,
                0,
                Intent(appContext, CoverRecheckReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        // RTC, not RTC_WAKEUP: a sleeping phone is not woken for it, and runs it as soon as it wakes.
        alarms.set(AlarmManager.RTC, System.currentTimeMillis() + RECHECK_AFTER_MS, recheck)
    }

    // The container observes the process lifecycle, so it must first be built on the main thread.
    private suspend fun container(): AppContainer =
        withContext(Dispatchers.Main) { (appContext as RafiqApplication).container }

    companion object {
        /** How long a render with cards stands before the widget checks the lock again. */
        const val RECHECK_AFTER_MS = 60_000L

        // Long enough to read on the cover screen; after that the card shows what your server says.
        private const val NOTE_FOR_MS = 60_000L
        private const val FETCH_BUDGET_MS = 4_000L
        private const val ANSWER_BUDGET_MS = 8_000L

        @Volatile private var instance: CoverScreen? = null

        /** The process's one [CoverScreen]. */
        fun of(context: Context): CoverScreen =
            instance ?: synchronized(this) { instance ?: CoverScreen(context).also { instance = it } }
    }
}
