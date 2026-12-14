package ai.tatawur.rafiq.bridge.auth

import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.api.MAX_AUTH_CALLBACK_URL_CHARS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The bridge's sign-ins, and the only door through which an `auth_required` event is made (ADR 0015, "What the
 * bridge opens"). Adapters hand it what they detected. It applies the rules, so no adapter can skip them:
 *
 * 1. The sign-in URL is https to a public host name, with no user info, no port but 443, and at most
 *    [MAX_AUTH_CALLBACK_URL_CHARS] characters ([SignInPage.parse]).
 * 2. A redirect flow's URL has one `redirect_uri` that is `http` to a loopback host on an explicit port
 *    ([CallbackUrlPolicy.signInCallback]).
 * 3. That callback port is eligible for the session and listened on right now ([SessionPorts.check]).
 * 4. The sign-in URL's `state`, if any, is kept.
 * 5. Each flow gets a random id of 128 bits and records its session. Your phone never names the session.
 * 6. A flow expires [DEFAULT_EXPIRY] after it opens. An adapter may ask for less, never more.
 * 7. One flow is open per session, and a new one closes the old as superseded. At most [maxOpen] are open on the
 *    bridge, and more are refused. A flow whose redirect is being sent (used) is never superseded and does not
 *    count, so its real outcome is the one recorded.
 * 8. A session opens at most [maxOpensPerMinute] flows in any 60 seconds, so an agent printing sign-ins in a loop
 *    cannot churn cards or ids. Over the limit nothing opens and one line is logged.
 *
 * Device-code flows follow rules 1 and 5 to 7. A flow moves from open to used (redirect flows only, see [claim])
 * to closed, and every flow that opened is closed exactly once, with one `auth_resolved`.
 *
 * Events come back two ways. What a caller asked for ([openDeviceCode], [openRedirect], [close], [closeSession])
 * is returned for the caller to log in its own order. What happens on its own (expiry, the callback port going
 * away, a callback finishing) is written through [emit].
 *
 * Thread-safe: every change happens under one lock, and nothing slow runs under it.
 *
 * @param ports the session's ports, or null when they cannot be known, which refuses every redirect flow.
 * @param redirects false when `RAFIQ_AUTH_RELAY=0`: no redirect flow opens, since nothing could finish it.
 * @param emit appends an event to a session's log.
 * @param scope runs the expiry timers and the port watches, or null for none (expiry is then checked only when a
 *   flow is used).
 * @param nowMs the clock, in milliseconds since the Unix epoch.
 */
@Suppress("LongParameterList", "TooManyFunctions") // Test seams; one function per step of the state machine.
class AuthFlows(
    private val ports: SessionPorts? = null,
    private val redirects: Boolean = true,
    private val emit: suspend (sessionId: String, payload: EventPayload) -> Unit = { _, _ -> },
    private val scope: CoroutineScope? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val maxOpen: Int = DEFAULT_MAX_OPEN,
    private val maxOpensPerMinute: Int = DEFAULT_MAX_OPENS_PER_MINUTE,
) {
    private enum class Status { OPEN, USED, CLOSED }

    private class Flow(
        val id: String,
        val sessionId: String,
        val provider: String,
        val callback: CallbackSpec?,
        val expiresAtMs: Long,
    ) {
        var status = Status.OPEN
        var wasUsed = false
        var connectFailures = 0
        val jobs = mutableListOf<Job>()

        override fun toString(): String = "Flow(id=$id, session=$sessionId, status=$status)"
    }

    private val lock = Any()
    private val flows = mutableMapOf<String, Flow>()

    // When each session last opened flows, for rule 8. Pruned as entries age out of the window.
    private val opensBySession = mutableMapOf<String, ArrayDeque<Long>>()

    /**
     * True when [port] is the callback port of a redirect flow of [sessionId] that is open, or used while its redirect
     * is being sent. Live previews never offer such a port (ADR 0015, attack 38).
     */
    fun isCallbackPort(
        sessionId: String,
        port: Int,
    ): Boolean =
        synchronized(lock) {
            flows.values.any { it.status != Status.CLOSED && it.sessionId == sessionId && it.callback?.port == port }
        }

    /** What [openRedirect] did: opened a flow, or refused, and why. */
    sealed interface RedirectStart

    /** A flow that opened: its id and the events to log, an older flow's `auth_resolved` first when it replaced one. */
    class Opened(
        val id: String,
        val events: List<EventPayload>,
    ) : RedirectStart

    /** One of rules 1 to 3 refused the flow, or the relay is off. Nothing opened. */
    data class Refused(
        val reason: RedirectRefusal,
    ) : RedirectStart

    /** Rule 7 or 8 refused the flow: the bridge has too many open, or the session opened too many. Nothing opened. */
    data object Limited : RedirectStart

    /**
     * Opens a device-code flow for [sessionId], or returns null when [url] breaks rule 1 or the bridge already has
     * [maxOpen] flows open.
     */
    fun openDeviceCode(
        sessionId: String,
        provider: String,
        url: String,
        code: String,
        expiresIn: Duration = DEFAULT_EXPIRY,
    ): Opened? {
        if (!isSignInUrl(url)) {
            logger.info(
                "A device-code sign-in in session {} was refused: its URL is not a public https page.",
                sessionId,
            )
            return null
        }
        return register(sessionId, provider, null, expiresIn) { id, expiresAtMs ->
            EventPayload.AuthRequired(
                id = id,
                provider = provider,
                kind = AuthKind.DEVICE_CODE,
                url = url,
                code = code,
                expiresAtMs = expiresAtMs,
            )
        }
    }

    /**
     * Opens a localhost-redirect flow for [sessionId]. When a rule is broken it opens nothing, logs why and returns
     * the refusal. The checks run in this order, and the first that fails is the answer: the relay is on, ports can
     * be seen, the URL is a sign-in with a loopback redirect, then the callback port's check. The URL is never logged.
     */
    suspend fun openRedirect(
        sessionId: String,
        provider: String,
        url: String,
        expiresIn: Duration = DEFAULT_EXPIRY,
    ): RedirectStart {
        val callback = if (isSignInUrl(url)) CallbackUrlPolicy.signInCallback(url) else null
        val refusal =
            when {
                !redirects -> {
                    RedirectRefusal.RELAY_OFF to "the sign-in relay is off (RAFIQ_AUTH_RELAY=0)"
                }

                ports == null -> {
                    RedirectRefusal.PORTS_UNKNOWN to
                        "the bridge cannot see which ports the session listens on"
                }

                callback == null -> {
                    RedirectRefusal.NOT_A_REDIRECT_SIGN_IN to
                        "its URL is not a public https page with one loopback http redirect_uri"
                }

                else -> {
                    ports.check(sessionId, callback.port).let { refusalFor(it) }
                }
            }
        if (refusal != null || callback == null) {
            logger.info("A redirect sign-in in session {} was refused: {}.", sessionId, refusal?.second)
            return Refused(refusal?.first ?: RedirectRefusal.NOT_A_REDIRECT_SIGN_IN)
        }
        return register(sessionId, provider, callback, expiresIn) { id, expiresAtMs ->
            EventPayload.AuthRequired(
                id = id,
                provider = provider,
                kind = AuthKind.REDIRECT,
                url = url,
                expiresAtMs = expiresAtMs,
                callbackPort = callback.port,
            )
        }?.also { watchPort(it.id, sessionId, callback.port) } ?: Limited
    }

    /**
     * Opens a redirect flow in the background and logs its events through [emit], for an adapter that detects a
     * sign-in where it cannot wait. Does nothing without a [scope].
     */
    fun offerRedirect(
        sessionId: String,
        provider: String,
        url: String,
    ) {
        scope?.launch {
            (openRedirect(sessionId, provider, url) as? Opened)?.events?.forEach { emit(sessionId, it) }
        }
    }

    /** What [inspect] and [claim] found for an id. */
    sealed interface Lookup {
        /** No redirect flow has this id, or it was forgotten. */
        data object Unknown : Lookup

        /** The flow's redirect was already sent. */
        data object AlreadyUsed : Lookup

        /** The flow expired, was superseded, or its session or callback port went away. */
        data object Closed : Lookup

        /** The flow is open, and for [claim], now used. */
        class Found(
            val id: String,
            val sessionId: String,
            val provider: String,
            val callback: CallbackSpec,
        ) : Lookup {
            override fun toString(): String = "Found(id=$id, session=$sessionId)"
        }
    }

    /** The redirect flow [id], without changing it. */
    fun inspect(id: String): Lookup = synchronized(lock) { lookup(id, claim = false) }

    /**
     * Moves the redirect flow [id] from open to used in one step, so only one caller can send its redirect. Every
     * other caller, at the same time or later, gets [Lookup.AlreadyUsed].
     */
    fun claim(id: String): Lookup = synchronized(lock) { lookup(id, claim = true) }

    /**
     * The claimed flow [id] could not connect to its tool, so nothing was sent. It goes back to open, at most
     * [MAX_CONNECT_FAILURES] times, and the failure after that closes it as failed.
     */
    suspend fun connectFailed(id: String) {
        val closed =
            synchronized(lock) {
                val flow = flows[id]?.takeIf { it.status == Status.USED } ?: return
                flow.connectFailures++
                if (flow.connectFailures <= MAX_CONNECT_FAILURES) {
                    flow.status = Status.OPEN
                    flow.wasUsed = false
                    null
                } else {
                    closeLocked(flow, AuthOutcome.FAILED)
                }
            }
        closed?.let { (flow, event) -> emitResolved(flow.sessionId, event) }
    }

    /** The claimed flow [id] sent its redirect, which ended as [outcome]. The flow is spent either way. */
    suspend fun finished(
        id: String,
        outcome: AuthOutcome,
    ) {
        val closed =
            synchronized(lock) {
                flows[id]?.takeIf { it.status == Status.USED }?.let { closeLocked(it, outcome) }
            }
        closed?.let { (flow, event) -> emitResolved(flow.sessionId, event) }
    }

    /** Closes flow [id] as [outcome]. Returns its `auth_resolved` to log, or null when it was already closed. */
    fun close(
        id: String,
        outcome: AuthOutcome,
    ): EventPayload.AuthResolved? =
        synchronized(lock) { flows[id]?.takeIf { it.status != Status.CLOSED }?.let { closeLocked(it, outcome) } }
            ?.second

    /** Closes every flow of [sessionId], for a session that ended. Returns the events to log. */
    fun closeSession(
        sessionId: String,
        outcome: AuthOutcome,
    ): List<EventPayload.AuthResolved> =
        synchronized(lock) {
            flows.values
                .filter { it.sessionId == sessionId && it.status != Status.CLOSED }
                .map { closeLocked(it, outcome).second }
        }

    private fun lookup(
        id: String,
        claim: Boolean,
    ): Lookup {
        val flow = flows[id]
        val callback = flow?.callback
        return when {
            flow == null || callback == null -> {
                Lookup.Unknown
            }

            flow.status == Status.USED || (flow.status == Status.CLOSED && flow.wasUsed) -> {
                Lookup.AlreadyUsed
            }

            flow.status == Status.CLOSED -> {
                Lookup.Closed
            }

            nowMs() >= flow.expiresAtMs -> {
                // Past its time but its timer has not run yet. The timer finds it closed and emits nothing.
                closeLocked(flow, AuthOutcome.EXPIRED).let { (expired, event) -> emitLater(expired.sessionId, event) }
                Lookup.Closed
            }

            else -> {
                if (claim) {
                    flow.status = Status.USED
                    flow.wasUsed = true
                }
                Lookup.Found(flow.id, flow.sessionId, flow.provider, callback)
            }
        }
    }

    private fun register(
        sessionId: String,
        provider: String,
        callback: CallbackSpec?,
        expiresIn: Duration,
        required: (id: String, expiresAtMs: Long) -> EventPayload.AuthRequired,
    ): Opened? {
        val now = nowMs()
        val expiresAtMs = now + expiresIn.coerceIn(Duration.ZERO, DEFAULT_EXPIRY).inWholeMilliseconds
        val opened =
            synchronized(lock) {
                forgetOld(now)
                if (!takeOpenSlot(sessionId, now)) return@synchronized Full.TOO_OFTEN
                // A used flow is mid-delivery: it neither blocks nor gets replaced, and settles with its own outcome.
                val previous = flows.values.filter { it.sessionId == sessionId && it.status == Status.OPEN }
                val openElsewhere = flows.values.count { it.status == Status.OPEN } - previous.size
                if (openElsewhere >= maxOpen) return@synchronized Full.BRIDGE_FULL
                val superseded = previous.map { closeLocked(it, AuthOutcome.SUPERSEDED).second }
                val flow = Flow(newId(), sessionId, provider, callback, expiresAtMs)
                flows[flow.id] = flow
                Opened(flow.id, superseded + required(flow.id, expiresAtMs))
            }
        if (opened !is Opened) {
            if (opened == Full.TOO_OFTEN) {
                logger.info(
                    "A sign-in in session {} was refused: it opened {} in the last minute.",
                    sessionId,
                    maxOpensPerMinute,
                )
            } else {
                logger.info("A sign-in in session {} was refused: {} sign-ins are open already.", sessionId, maxOpen)
            }
            return null
        }
        scheduleExpiry(opened.id, sessionId, expiresAtMs - now)
        return opened
    }

    private enum class Full { TOO_OFTEN, BRIDGE_FULL }

    /** Counts an open for [sessionId] at [now] and returns true, or false when it already had its share (rule 8). */
    private fun takeOpenSlot(
        sessionId: String,
        now: Long,
    ): Boolean {
        opensBySession.values.forEach { opens ->
            while (opens.isNotEmpty() &&
                now - opens.first() >= MINUTE_MS
            ) {
                opens.removeFirst()
            }
        }
        opensBySession.values.removeAll { it.isEmpty() }
        val opens = opensBySession.getOrPut(sessionId) { ArrayDeque() }
        if (opens.size >= maxOpensPerMinute) return false
        opens.addLast(now)
        return true
    }

    private fun scheduleExpiry(
        id: String,
        sessionId: String,
        afterMs: Long,
    ) {
        val job =
            scope?.launch {
                delay(afterMs.milliseconds)
                closeAndEmit(id, sessionId, AuthOutcome.EXPIRED)
            } ?: return
        attach(id, job)
    }

    /** Closes the flow once its callback port has been gone for two polls ([SessionPorts.watch] counts them). */
    private fun watchPort(
        id: String,
        sessionId: String,
        port: Int,
    ) {
        val watched = ports ?: return
        val job =
            scope?.launch {
                try {
                    watched.watch(sessionId).first { list -> list.none { it.port == port } }
                    closeAndEmit(id, sessionId, AuthOutcome.CANCELLED)
                } catch (_: NoSuchElementException) {
                    // The watch ended without a list: ports cannot be listed here. Expiry still closes the flow.
                }
            } ?: return
        attach(id, job)
    }

    private fun attach(
        id: String,
        job: Job,
    ) {
        val keep = synchronized(lock) { flows[id]?.takeIf { it.status != Status.CLOSED }?.jobs?.add(job) == true }
        if (!keep) job.cancel()
    }

    /** Closes [flow] and stops its timers. Returns the flow and its `auth_resolved`. Call under [lock]. */
    private fun closeLocked(
        flow: Flow,
        outcome: AuthOutcome,
    ): Pair<Flow, EventPayload.AuthResolved> {
        flow.status = Status.CLOSED
        flow.jobs.forEach { it.cancel() }
        flow.jobs.clear()
        return flow to EventPayload.AuthResolved(flow.id, outcome)
    }

    /**
     * Closes flow [id] from one of its own timers. Closing cancels the flow's timers, this one included, so the
     * event is written without cancellation.
     */
    private suspend fun closeAndEmit(
        id: String,
        sessionId: String,
        outcome: AuthOutcome,
    ) {
        val event = close(id, outcome) ?: return
        withContext(NonCancellable) { emitResolved(sessionId, event) }
    }

    private suspend fun emitResolved(
        sessionId: String,
        event: EventPayload.AuthResolved,
    ) {
        try {
            emit(sessionId, event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalArgumentException) {
            // The session is gone from the log, so there is no card left to clear.
            logger.debug("Sign-in {} closed for a session the log no longer has: {}", event.id, failure.javaClass)
        }
    }

    private fun emitLater(
        sessionId: String,
        event: EventPayload.AuthResolved,
    ) {
        scope?.launch { emitResolved(sessionId, event) }
    }

    /** Drops closed flows once their time is up, after which their id is simply unknown. Call under [lock]. */
    private fun forgetOld(now: Long) {
        flows.values.removeAll { it.status == Status.CLOSED && now >= it.expiresAtMs }
    }

    private fun refusalFor(check: PortCheck): Pair<RedirectRefusal, String>? =
        when (check) {
            is PortCheck.Eligible -> {
                null
            }

            PortCheck.Reserved -> {
                RedirectRefusal.PORT_RESERVED to
                    "its callback port is one of Rafiq's own or below 1024"
            }

            PortCheck.NotListening -> {
                RedirectRefusal.PORT_NOT_LISTENING to "nothing listens on its callback port"
            }

            PortCheck.NotInSession -> {
                RedirectRefusal.PORT_NOT_IN_SESSION to "its callback port belongs to a process outside the session"
            }

            PortCheck.Unknown -> {
                RedirectRefusal.PORTS_UNKNOWN to
                    "the bridge cannot tell who listens on its callback port"
            }
        }

    private fun isSignInUrl(url: String): Boolean =
        url.length <= MAX_AUTH_CALLBACK_URL_CHARS && SignInPage.parse(url) != null

    private fun newId(): String {
        val bytes = ByteArray(ID_BYTES)
        random.nextBytes(bytes)
        return ID_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        /** How long a sign-in stays open (rule 6). */
        val DEFAULT_EXPIRY: Duration = 10.minutes

        /** The most sign-ins open on the bridge at once (rule 7). */
        const val DEFAULT_MAX_OPEN = 4

        /** The most flows one session opens in any 60 seconds (rule 8). */
        const val DEFAULT_MAX_OPENS_PER_MINUTE = 6

        private const val MINUTE_MS = 60_000L

        /**
         * Appends `auth_resolved` with outcome `cancelled` for every sign-in [openInLog] lists, at start-up. Flows
         * live in memory only, so a card a restart left open could never finish.
         */
        suspend fun endLeftovers(
            openInLog: suspend () -> List<Pair<String, String>>,
            append: suspend (sessionId: String, payload: EventPayload) -> Unit,
        ) {
            for ((sessionId, authId) in openInLog()) {
                append(
                    sessionId,
                    EventPayload.AuthResolved(authId, AuthOutcome.CANCELLED),
                )
            }
        }

        /** How many times a claimed flow may fail to connect and go back to open. */
        const val MAX_CONNECT_FAILURES = 3

        /** 128 random bits. */
        private const val ID_BYTES = 16
        private const val ID_PREFIX = "auth_"

        private val logger = LoggerFactory.getLogger(AuthFlows::class.java)
    }
}

/** Why [AuthFlows.openRedirect] refused a flow before any was opened. The URL is never part of it. */
enum class RedirectRefusal {
    /** `RAFIQ_AUTH_RELAY=0`. */
    RELAY_OFF,

    /** The bridge cannot see which ports the session listens on, or cannot tell who listens on the callback port. */
    PORTS_UNKNOWN,

    /** The URL is not a public https sign-in page with one loopback http `redirect_uri` on an explicit port. */
    NOT_A_REDIRECT_SIGN_IN,

    /** The callback port is one of Rafiq's own, or below 1024. */
    PORT_RESERVED,

    /** Nothing listens on the callback port. */
    PORT_NOT_LISTENING,

    /** A process outside the session listens on the callback port. */
    PORT_NOT_IN_SESSION,
}
