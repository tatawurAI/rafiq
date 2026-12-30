package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.SessionLoad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * One shared flow per session and pairing, for everything on your phone that follows the session (see
 * [SharedByKey]). A new pairing, or none, stops every flow of the one before at once, its socket included, and moves
 * each collector to a flow of the new one.
 *
 * The pairing's generation moves on with every change of the credentials, a new token included. Only the generation
 * goes into a key, never the token. It is worked out from the credentials as they are at the moment of asking, never
 * from a copy that may lag behind them, so a collector that joins just after a change never gets the flow, or the
 * chat, of the pairing before.
 */
internal class LiveSessions(
    scope: CoroutineScope,
    private val credentials: StateFlow<BridgeCredentials?>,
    stopAfter: Duration,
) {
    private val shared = SharedByKey<LiveKey, SessionLoad>(scope, stopAfter)
    private val lock = Any()
    private var pairing = Pairing(0, credentials.value)

    init {
        scope.launch {
            credentials.collect {
                val now = current()
                shared.retire { key -> key.generation != now.generation }
            }
        }
    }

    /** The keys of the flows that run now, for tests that nothing is left behind. */
    val keys: Set<LiveKey> get() = shared.keys

    /**
     * Session [sessionId]'s shared flow, started with [start] for the credentials of the pairing, or null when
     * unpaired. A new token for the server whose chat this collector showed starts a new flow, whose loading state
     * this collector skips: it keeps the chat it has until the new flow is ready (ADR 0020). Another server, or
     * none, shows its loading state.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // flatMapLatest
    fun open(
        sessionId: String,
        start: (BridgeCredentials?) -> Flow<SessionLoad>,
    ): Flow<SessionLoad> =
        flow {
            var shownFrom: String? = null
            credentials
                .map { current() }
                .distinctUntilChanged { old, new -> old.generation == new.generation }
                .flatMapLatest { paired ->
                    val server = paired.credentials?.baseUrl
                    shared
                        .flow(LiveKey(sessionId, paired.generation), ::isCurrent) { start(paired.credentials) }
                        .filter { load -> load !is SessionLoad.Loading || shownFrom == null || shownFrom != server }
                        .onEach { load -> if (load is SessionLoad.Ready) shownFrom = server }
                }.collect { emit(it) }
        }

    /** The pairing for the credentials as they are now, a new generation if they changed since last asked. */
    private fun current(): Pairing =
        synchronized(lock) {
            val paired = credentials.value
            if (pairing.credentials != paired) pairing = Pairing(pairing.generation + 1, paired)
            pairing
        }

    private fun isCurrent(key: LiveKey): Boolean = key.generation == current().generation

    /** The credentials the app is paired with, and which change of them this is. */
    private class Pairing(
        val generation: Int,
        val credentials: BridgeCredentials?,
    )
}

/** One session's shared flow, opened for pairing [generation]. It holds no token, so printing it leaks none. */
internal data class LiveKey(
    val sessionId: String,
    val generation: Int,
)
