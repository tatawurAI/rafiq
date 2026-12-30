package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.Reduction
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.roomFor
import ai.tatawur.rafiq.client.toListItems
import ai.tatawur.rafiq.client.withoutValue
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthErrorCodes
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The app's [SessionRepository]: the cache first, then the bridge. Everything here is plain Kotlin, so
 * the reconnect and replay rules run in JVM tests (ADR 0011). :android supplies the ports.
 *
 * - [openSession] shows a loading state, loads the history in one request, shows it in one state, and then holds a
 *   socket open while the app is in the foreground. Each event is cached before it is applied, and every reconnect
 *   resumes after the newest applied `seq` (ADR 0005). A gap in `seq` reconnects at once and replays what was missed.
 *   Every collector of one session shares one such flow, so a session has one socket and one fold however many
 *   parts of the app follow it, and [session] is the same flow without the loading state.
 * - [sessions] shows the cached list, then polls `GET /sessions/summaries` while the app is in the
 *   foreground. [refresh] asks once more at once, and [latestSummaries] holds the newest answer.
 *
 * @param scope lives as long as the app. It keeps [connection] up to date and loads, in the background, the history
 *   of the sessions you are likely to open next.
 * @param work runs the folding and decoding, which takes a while for a long history, off the screen's thread.
 * @param nowMs the wall clock in milliseconds since the Unix epoch, for [ConnectionState.Offline.retryAtMs].
 * @param onApplied called with each event once it is cached and applied, for debug logging.
 * @param onRejected called with the HTTP status when the bridge refuses a socket handshake for a reason
 *   other than the token, for debug logging.
 * @param onFailed called with each failure the repository recovered from, such as a cache error while a session
 *   opened, for the log.
 */
@Suppress("LongParameterList", "TooManyFunctions") // Separate ports keep test fakes plain; one socket loop's steps.
class SyncingSessionRepository(
    http: HttpTransport,
    private val source: EventSource,
    store: EventStore,
    private val conditions: AppConditions,
    private val credentials: StateFlow<BridgeCredentials?>,
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher,
    private val nowMs: () -> Long,
    random: Random = Random.Default,
    private val pollInterval: Duration = 5.seconds,
    private val onApplied: (Event) -> Unit = {},
    private val onRejected: (status: Int) -> Unit = {},
    private val onFailed: (SyncFailure) -> Unit = {},
) : SessionRepository {
    // Every cache error arrives as a CacheException, so the code below catches that and not every bug with it.
    private val store: EventStore = GuardedEventStore(store)
    private val api = BridgeApi(http) { credentials.value }
    private val backoff = Backoff(random)
    private val link = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    private val folds = SessionFolds(this.store, credentials.value?.baseUrl)
    private val loader =
        HistoryLoader(api, this.store, folds, { credentials.value?.baseUrl }, onApplied) { answer -> answer.noting() }
    private val opening = OpenSessions()

    // Each session's one shared flow, keyed by the pairing it was opened for, so a new pairing never sees an old one's.
    private val live = SharedByKey<LiveKey, SessionLoad>(scope, LIVE_STOP)

    // The pairing the shared flows are opened for. Its generation moves on with every change of the credentials, a
    // new token included, and only the generation goes into a key, never the token. Worked out from the credentials
    // as they are at the moment of asking, never from a copy that may lag behind them.
    private val pairingLock = Any()
    private var pairing = Pairing(0, credentials.value)
    private val prefetcher =
        BacklogPrefetcher(
            folds,
            opening,
            this.store,
            load = loader::loadQuietly,
            nowMs = nowMs,
            firstWaitMs = (pollInterval * 2).inWholeMilliseconds,
            onFailed = onFailed,
        )

    // How many collectors the session list has: the background loads run only while it is on screen.
    private val listViews = MutableStateFlow(0)

    // While a socket is open or retrying it speaks for the link, and the list poll stays quiet.
    private val openSockets = AtomicInteger(0)

    // The newest summaries answer, kept with the server that gave it. It is read only while that server is the paired
    // one, and dropped when the pairing moves to another server, so pairing away and back never brings back a list
    // from before. A new token for the same server keeps it.
    private val fetched = MutableStateFlow<FetchedSummaries?>(null)

    // The summaries request on its way, which the poll and a refresh share, so one never waits behind the other.
    private val flightLock = Mutex()
    private var flight: Flight? = null

    // The first value is worked out here, not by the coroutine that keeps it current: the first screen
    // reads it before that coroutine runs, and a paired app must never look unpaired, even for a frame.
    override val connection: StateFlow<ConnectionState> =
        combine(credentials, link, ::connectionFor)
            .stateIn(scope, SharingStarted.Eagerly, connectionFor(credentials.value, link.value))

    /**
     * The newest `GET /sessions/summaries` answer this process fetched from the current pairing, never the cache from
     * an earlier run, or null before the first one and after the pairing changes. Kept current while [sessions] is
     * collected and by [refresh].
     */
    val latestSummaries: StateFlow<PolledSummaries?> =
        combine(fetched, credentials) { answer, paired -> answer?.takeIf { it.baseUrl == paired?.baseUrl }?.polled }
            .stateIn(scope, SharingStarted.Eagerly, null)

    override val listUpdatedAtMs: StateFlow<Long?> =
        latestSummaries
            .map { it?.fetchedAtMs }
            .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // Only an answer from another server is dropped, so a newer answer that landed first is kept.
        scope.launch {
            credentials.collect { paired ->
                fetched.update { answer -> answer?.takeIf { it.baseUrl == paired?.baseUrl } }
            }
        }
        // Folds hold what one server sent. Another server, or none, starts from nothing; a new token does not.
        scope.launch {
            credentials.map { it?.baseUrl }.distinctUntilChanged().collect { baseUrl ->
                folds.pairWith(baseUrl)
                prefetcher.reset()
            }
        }
        // A new pairing, or none, stops every session's flow of the one before, its socket included, at once.
        scope.launch {
            credentials.collect {
                val now = currentPairing()
                live.retire { key -> key.generation != now.generation }
            }
        }
        // One thread at most, so the background never takes more of the phone than one load needs.
        scope.launch(work.limitedParallelism(1)) { whileAllowed { _ -> prefetchWhileListed() } }
    }

    /**
     * Loads in the background after each list answer, while the session list is on screen and no session's view is
     * open. A view that opens stops the round in progress, so its own load has the link and the cache to itself. An
     * answer older than one poll interval, as the one left from before the app went to the background or into a
     * session, starts nothing.
     */
    private suspend fun prefetchWhileListed() {
        combine(listViews, opening.views) { lists, views -> lists > 0 && views == 0 }
            .distinctUntilChanged()
            .collectLatest { idle ->
                if (!idle) return@collectLatest
                latestSummaries
                    .filterNotNull()
                    .filter { nowMs() - it.fetchedAtMs <= pollInterval.inWholeMilliseconds }
                    .collect { prefetcher.prefetch(it.summaries) }
            }
    }

    override fun sessions(): Flow<List<SessionListItem>> =
        channelFlow {
            send(store.summaries().toListItems())
            // Every answer reaches the list, the poll's below and any refresh's.
            launch {
                fetched.collect { answer ->
                    if (answer != null &&
                        answer.baseUrl == credentials.value?.baseUrl
                    ) {
                        send(answer.polled.summaries.toListItems())
                    }
                }
            }
            whileAllowed { _ ->
                while (true) {
                    pollOnce()
                    delay(pollInterval)
                }
            }
        }.onStart { listViews.update { it + 1 } }
            .onCompletion { listViews.update { it - 1 } }

    override suspend fun refresh(): CommandResult<Unit> {
        if (credentials.value == null) return CommandResult.Unauthorized
        return when (val result = pollOnce()) {
            is CommandResult.Ok -> CommandResult.Ok(Unit)
            else -> result.withoutValue()
        }
    }

    /** The states of [openSession] once it is ready. It shares that flow, so it opens no socket of its own. */
    override fun session(sessionId: String): Flow<SessionScreenState> =
        openSession(sessionId).mapNotNull { (it as? SessionLoad.Ready)?.state }

    /**
     * The session behind a [CatchUpHold] (ADR 0020, ADR 0022). It starts from the session's
     * kept fold, so the cached history is not folded again, and always asks your server what is new with
     * `GET /sessions/{id}/events` before it shows anything: a chat is drawn only once it is known to be current. It
     * caches and folds the answer, shows it once, and only then opens the socket for what comes next. The loading
     * state has no spinner for its first [PROGRESS_DELAY], so a quick answer shows none. Without the history in
     * hand, because the bridge predates the route or could not be reached, the socket replays it instead and the
     * view still sees one state: when the socket has been quiet for [QUIET_SOCKET], or when the link goes down and
     * the cache is all there is (ADR 0020).
     *
     * Every collector of the session shares one flow, which runs while any of them collects and for [LIVE_STOP] after
     * the last one leaves. Each time the app comes back to the foreground, or the network or the link changes, it
     * loads what is new in one request again and shows it in one state, and never goes back to the loading state once
     * it showed the chat.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // flatMapLatest
    override fun openSession(sessionId: String): Flow<SessionLoad> =
        flow {
            // The server whose chat this collector last showed. A new token for it starts a new flow, whose loading
            // state this collector skips: it keeps the chat it has until the new flow is ready (ADR 0020).
            var shownFrom: String? = null
            credentials
                .map { currentPairing() }
                .distinctUntilChanged { old, new -> old.generation == new.generation }
                .flatMapLatest { paired ->
                    live
                        .flow(LiveKey(sessionId, paired.generation), ::isCurrent) {
                            channelFlow {
                                opening.enter(sessionId)
                                try {
                                    showSession(sessionId, paired.credentials)
                                } finally {
                                    opening.leave(sessionId)
                                }
                            }.flowOn(work)
                        }.filter { load ->
                            load !is SessionLoad.Loading || shownFrom == null ||
                                shownFrom != paired.credentials?.baseUrl
                        }.onEach { load ->
                            if (load is SessionLoad.Ready) shownFrom = paired.credentials?.baseUrl
                        }
                }.collect { emit(it) }
        }

    /** The pairing for the credentials as they are now, a new generation if they changed since last asked. */
    private fun currentPairing(): Pairing =
        synchronized(pairingLock) {
            val paired = credentials.value
            if (pairing.credentials != paired) pairing = Pairing(pairing.generation + 1, paired)
            pairing
        }

    private fun isCurrent(key: LiveKey): Boolean = key.generation == currentPairing().generation

    /** The keys of the sessions' shared flows that run now, for tests that nothing is left behind. */
    internal fun liveKeys(): Set<LiveKey> = live.keys

    @Suppress("LongMethod") // One session view's load and socket, kept in one place so their order reads plainly.
    private suspend fun ProducerScope<SessionLoad>.showSession(
        sessionId: String,
        pairedAs: BridgeCredentials?,
    ) {
        // The loading state goes out before the cache is read, so a long refold never leaves the screen empty. It
        // names the session from the kept fold or the list, both in memory.
        val hold = CatchUpHold(folds.peek(sessionId) ?: SessionScreenState(sessionId), listed(sessionId))
        // The socket loop, the quiet timer and the spinner timer all report to the hold.
        val lock = Mutex()

        suspend fun show(next: SessionLoad?) {
            if (next != null) send(next)
        }
        show(hold.first())
        if (pairedAs != null) {
            launch {
                delay(PROGRESS_DELAY)
                lock.withLock { show(hold.slow()) }
            }
        }
        var state = currentOrEmpty(sessionId, pairedAs?.baseUrl)
        lock.withLock {
            hold.applied(state)
            if (pairedAs == null) show(hold.release())
        }
        var quiet: Job? = null
        val watch =
            object : SocketWatch {
                override fun heard() {
                    quiet?.cancel()
                    if (!hold.holding) return
                    quiet =
                        launch {
                            delay(QUIET_SOCKET)
                            lock.withLock { show(hold.release()) }
                        }
                }

                override fun closed() {
                    quiet?.cancel()
                }

                override suspend fun down() {
                    lock.withLock { show(hold.release()) }
                }
            }
        // Unpaired, the cached chat is all there is. Pairing starts a new flow of the session.
        if (pairedAs == null) awaitCancellation()
        val kept = KeptOnStop()
        var resumed = false
        try {
            whileAllowed(pairedAs) { paired ->
                // Back from the background, or after the link changed, with the chat on screen: catch up in one
                // request again, but for no longer than [REHOLD_LIMIT].
                val reheld = resumed && !hold.holding
                if (reheld) lock.withLock { hold.rehold() }
                resumed = true
                counted {
                    val commit: suspend (SessionScreenState) -> Unit = { next ->
                        state = next
                        kept.moved(paired.baseUrl)
                        lock.withLock { show(hold.applied(next)) }
                    }
                    if (hold.holding) {
                        link.value = ConnectionState.Connecting
                        val complete =
                            if (reheld) {
                                withTimeoutOrNull(REHOLD_LIMIT) { heldLoad(sessionId, paired, { state }, commit) }
                            } else {
                                heldLoad(sessionId, paired, { state }, commit)
                            }
                        kept.keep(state)
                        // The chat is on screen already, so what the socket brings next shows as it comes: a card
                        // you wait for never waits behind a request that is slow or failed.
                        if (complete == true || reheld) lock.withLock { show(hold.release()) }
                    }
                    stream(paired, { state }, watch, commit)
                }
            }
        } finally {
            kept.keep(state)
        }
    }

    /**
     * The view's load at open, as [HistoryLoader.load] with a confirm. Returns true when it brought everything. A cache
     * error drops the session's cached history and counts as a load that ended short, so the socket carries on from
     * the chat in memory and the next open loads the history again.
     */
    private suspend fun heldLoad(
        sessionId: String,
        paired: BridgeCredentials,
        current: () -> SessionScreenState,
        commit: suspend (SessionScreenState) -> Unit,
    ): Boolean =
        folds.inView(sessionId) {
            try {
                // A background load may have cached part of the history before this view stopped it.
                val loaded = folds.current(sessionId, paired.baseUrl)
                if (loaded.lastSeq > current().lastSeq) commit(loaded)
                loader.load(current(), confirm = true, commit = commit) == Loaded.COMPLETE
            } catch (failed: CacheException) {
                // Still inside the session's loader lock, so no background write of it lands after the drop.
                dropCache(sessionId, failed)
                false
            }
        }

    /** [SessionFolds.current], or an empty fold after a cache error, which drops the session's cached history. */
    private suspend fun currentOrEmpty(
        sessionId: String,
        pairedWith: String?,
    ): SessionScreenState =
        try {
            folds.current(sessionId, pairedWith)
        } catch (failed: CacheException) {
            // In the session's loader lock, which stops a background load of it first, as the view's load does.
            folds.inView(sessionId) { dropCache(sessionId, failed) }
            SessionScreenState(sessionId)
        }

    /**
     * Drops the cached history and fold of [sessionId] after a cache error, so the next load starts clean, and reports
     * it once. Call it inside [SessionFolds.inView] for the session, so it never overlaps a background write of it. A
     * cache too broken to delete from is left as it is: its next read fails the same way and lands here.
     */
    @Suppress("SwallowedException") // Reported above; a second error from the same cache adds nothing.
    private suspend fun dropCache(
        sessionId: String,
        failed: CacheException,
    ) {
        onFailed(SyncFailure.of(SyncFailure.Kind.CACHE, sessionId, seq = null, failed))
        folds.forget(sessionId)
        try {
            store.forgetSession(sessionId)
        } catch (_: CacheException) {
            Unit
        }
    }

    /** The session as the newest list answer names it, for a header before anything is read from the cache. */
    private fun listed(sessionId: String): Session? =
        latestSummaries.value
            ?.summaries
            ?.firstOrNull { it.session.id == sessionId }
            ?.session

    /**
     * Puts a session's fold back into [folds] when a load ends and when its flow stops, not on every event: keeping a
     * fold estimates its size, which walks the whole chat (ADR 0022).
     */
    private inner class KeptOnStop {
        private var pairing: String? = null
        private var moved = false

        /** A state from the server at [baseUrl] was applied, and is not kept yet. */
        fun moved(baseUrl: String) {
            pairing = baseUrl
            moved = true
        }

        /** Keeps [state] if anything moved since the last time. */
        fun keep(state: SessionScreenState) {
            if (!moved) return
            moved = false
            folds.put(state, pairing)
        }
    }

    @Suppress("TooGenericExceptionCaught") // A cache that fails to read shows nothing more; it must not crash the view.
    override suspend fun earlierConversation(
        state: SessionScreenState,
        threadId: String,
    ): EarlierHistory =
        withContext(work) {
            try {
                store.earlierHistory(state, threadId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                super.earlierConversation(state, threadId)
            }
        }

    override suspend fun earlierRoom(
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory = withContext(work) { window.roomFor(page) }

    @Suppress("TooGenericExceptionCaught") // As above: the window stays as it was, and says the read failed.
    override suspend fun earlierPage(
        state: SessionScreenState,
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory =
        withContext(work) {
            try {
                when (page) {
                    EarlierPage.OLDER -> store.earlierOlder(state, window)
                    EarlierPage.NEWER -> store.earlierNewer(state, window)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                window.copy(failed = page)
            }
        }

    /** How many times a fold was walked whole to estimate its size ([SessionFolds.sizeWalks]). */
    internal fun foldSizeWalks(): Int = folds.sizeWalks

    override suspend fun agents(): CommandResult<List<String>> = api.agents().noting()

    override suspend fun createSession(
        agent: String,
        projectPath: String,
        title: String?,
        modeId: String?,
    ): CommandResult<Session> = api.createSession(agent, projectPath, title, modeId).noting()

    override suspend fun setMode(
        sessionId: String,
        modeId: String,
    ): CommandResult<Unit> = api.setMode(sessionId, modeId).noting()

    override suspend fun projects(): CommandResult<ProjectsOverview> = api.projects().noting()

    override suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing> =
        api.projectFolders(path).noting()

    override suspend fun prompt(
        sessionId: String,
        text: String,
        clientId: String?,
        imageIds: List<String>,
    ): CommandResult<Unit> = api.prompt(sessionId, text, clientId, imageIds).noting()

    override suspend fun uploadImage(
        sessionId: String,
        bytes: ByteArray,
        mimeType: String,
    ): CommandResult<UploadedImage> = api.uploadImage(sessionId, bytes, mimeType).noting()

    override suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview> =
        api.hookSetup(sessionId).noting()

    override suspend fun installHooks(
        sessionId: String,
        previewHash: String,
        addGitExclude: Boolean,
    ): CommandResult<Unit> = api.installHooks(sessionId, previewHash, addGitExclude).noting()

    override suspend fun removeHooks(
        sessionId: String,
        previewHash: String,
    ): CommandResult<Unit> = api.removeHooks(sessionId, previewHash).noting()

    override suspend fun terminalHistory(
        sessionId: String,
        window: Int?,
        lines: Int,
    ): CommandResult<TerminalHistory> = api.terminalHistory(sessionId, window, lines).noting()

    override suspend fun cancel(
        sessionId: String,
        threadId: String,
    ): CommandResult<Unit> = api.cancel(sessionId, threadId).noting()

    override suspend fun approve(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>?,
    ): CommandResult<Unit> = api.approve(approvalId, optionId, answers).noting()

    override suspend fun postAuthCallback(
        authId: String,
        url: String,
    ): CommandResult<AuthCallbackResponse> = api.postAuthCallback(authId, url).noting()

    override suspend fun openPreview(
        previewId: String,
        path: String,
    ): CommandResult<PreviewOpenResponse> = api.openPreview(previewId, path).noting()

    override suspend fun openPort(
        sessionId: String,
        port: Int,
    ): CommandResult<PortOpen> = api.openPort(sessionId, port).noting()

    override suspend fun closePreview(previewId: String): CommandResult<Unit> = api.closePreview(previewId).noting()

    override suspend fun startSignIn(
        sessionId: String,
        url: String,
    ): CommandResult<SignInStart> = api.startSignIn(sessionId, url).noting()

    override fun noteResult(result: CommandResult<*>) {
        result.noting()
    }

    /**
     * Runs [block] while the app is in the foreground and paired, restarting it when the pairing changes. With
     * [only], it runs only while the app is paired with exactly those credentials.
     */
    private suspend fun whileAllowed(
        only: BridgeCredentials? = null,
        block: suspend (BridgeCredentials) -> Unit,
    ) {
        combine(conditions.foreground, credentials) { foreground, paired ->
            paired.takeIf { foreground && (only == null || it == only) }
        }.distinctUntilChanged()
            .collectLatest { paired -> if (paired != null) block(paired) }
    }

    /**
     * Fetches the summaries once, caches them and passes them on through [fetched]. A call while a request to the
     * same server is on its way waits for that request's answer instead of sending another, so answers land in the
     * order they were asked for and a pull never waits out two timeouts. The request runs in the repository's
     * scope, so a caller that gives up does not cancel it for the others.
     */
    private suspend fun pollOnce(): CommandResult<List<SessionSummary>> {
        val baseUrl = credentials.value?.baseUrl
        val joined =
            flightLock.withLock {
                flight?.takeIf { it.baseUrl == baseUrl && it.answer.isActive }
                    ?: Flight(baseUrl, CompletableDeferred()).also { next ->
                        flight = next
                        scope.launch { next.answer.completeWith(runCatching { fetchOnce() }) }
                    }
            }
        return joined.answer.await()
    }

    private suspend fun fetchOnce(): CommandResult<List<SessionSummary>> {
        val paired = credentials.value
        // A pull can join this request after it left, so the list is only known to be as new as the asking.
        val askedAtMs = nowMs()
        val result = api.summaries()
        // An answer from a server that is no longer paired says nothing about the link or the list.
        if (paired == null || paired.baseUrl != credentials.value?.baseUrl) return result
        if (openSockets.get() == 0) {
            when (result) {
                is CommandResult.Ok -> {
                    link.value = ConnectionState.Live
                }

                CommandResult.Offline -> {
                    link.value =
                        ConnectionState.Offline(nowMs() + pollInterval.inWholeMilliseconds)
                }

                else -> {
                    result.noting()
                }
            }
        }
        if (result is CommandResult.Ok) {
            store.replaceSummaries(result.value)
            fetched.value = FetchedSummaries(paired.baseUrl, PolledSummaries(result.value, askedAtMs))
        }
        return result
    }

    /** Runs [block] as one of [openSockets], so the list poll leaves the link state to it. */
    private suspend fun counted(block: suspend () -> Unit) {
        openSockets.incrementAndGet()
        try {
            block()
        } finally {
            openSockets.decrementAndGet()
        }
    }

    /**
     * Keeps one session's socket going until cancelled or the token is refused. An event that fails to apply
     * [APPLY_ATTEMPTS] times in a row is reported once and then tried less often, with the link shown as offline until
     * the next try and the chat as far as it got. A cache that cannot store it, as when the disk is full or the
     * database is busy, may recover at any moment, so it is tried at the longest backoff. Any other failure, as when
     * the reducer throws, will most likely fail again, so it is tried every [STUCK_RETRY]. Neither stops for good.
     */
    @Suppress("CyclomaticComplexMethod") // One loop over the ways a socket ends, each with its own wait.
    private suspend fun stream(
        paired: BridgeCredentials,
        current: () -> SessionScreenState,
        watch: SocketWatch,
        commit: suspend (SessionScreenState) -> Unit,
    ) {
        var attempt = 0
        var quietRetry = false
        val failing = FailingEvent()
        while (true) {
            if (!quietRetry) link.value = ConnectionState.Connecting
            val result = connectOnce(paired, current, watch, commit)
            quietRetry = false
            if (result.progressed) attempt = 0
            if (result.end == StreamEnd.REFUSED) {
                link.value = ConnectionState.Unauthorized
                watch.down()
                return
            }
            val failure = result.failure
            val times = failure?.let { failing.again(it.seq) } ?: 0
            if (failure != null && times >= APPLY_ATTEMPTS) {
                if (times == APPLY_ATTEMPTS) {
                    onFailed(SyncFailure.of(SyncFailure.Kind.APPLY, current().sessionId, failure.seq, failure.thrown))
                }
                val transient = failure.thrown is CacheException
                waitToRetry(if (transient) backoff.delayFor(LONGEST_BACKOFF) else STUCK_RETRY, watch)
                continue
            }
            when {
                // A change on your tailnet fixes it, not a new pairing: say so, keep the token, retry slowly.
                result.end == StreamEnd.IDENTITY -> {
                    link.value = ConnectionState.IdentityRefused
                    watch.down()
                    waitLongest()
                }

                // The socket was making progress, so the missing events are a replay away.
                result.end == StreamEnd.GAP && result.progressed -> {
                    Unit
                }

                // A socket that worked and then broke while the phone still has a network is most often a blip
                // on the way, such as a ping the link was slow to answer. Open a new one at once, without saying
                // the link is lost. If that one fails as well, the backoff below says so.
                result.end == StreamEnd.DROPPED && result.held && conditions.networkAvailable.value -> {
                    quietRetry = true
                }

                else -> {
                    // A refused host or origin (421, 403) needs a change on your server, so asking again soon
                    // is pointless. Wait the longest backoff straight away.
                    if (result.end == StreamEnd.REJECTED) attempt = LONGEST_BACKOFF
                    waitToRetry(backoff.delayFor(attempt), watch)
                    attempt++
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever breaks the socket, the answer is to reconnect.
    private suspend fun connectOnce(
        paired: BridgeCredentials,
        current: () -> SessionScreenState,
        watch: SocketWatch,
        commit: suspend (SessionScreenState) -> Unit,
    ): ConnectResult {
        var progressed = false
        var openedAtMs: Long? = null
        var failure: FailedApply? = null
        val state = current()
        val end =
            try {
                coroutineScope {
                    // A socket on a network the phone has lost can take a while to fail on its own. Stop
                    // at once, so the screen says Offline and the retry waits for the network.
                    val networkGone =
                        launch {
                            conditions.networkAvailable.first { !it }
                            throw StreamBroken(StreamEnd.DROPPED)
                        }
                    val url = eventsUrl(paired.baseUrl, state.sessionId, state.lastSeq)
                    source.open(url, paired.token).collect { frame ->
                        when (frame) {
                            SocketFrame.Opened -> {
                                openedAtMs = nowMs()
                                link.value = ConnectionState.Live
                            }

                            is SocketFrame.Text -> {
                                if (applyFrame(frame.text, current(), commit)) progressed = true
                            }
                        }
                        watch.heard()
                    }
                    networkGone.cancel()
                }
                StreamEnd.DROPPED
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (broken: StreamBroken) {
                failure = broken.failure
                broken.end
            } catch (rejected: HandshakeRejectedException) {
                if (rejected.code == AuthErrorCodes.IDENTITY_MISMATCH) {
                    StreamEnd.IDENTITY
                } else {
                    handshakeEnd(rejected.status)
                }
            } catch (_: Exception) {
                StreamEnd.DROPPED
            } finally {
                watch.closed()
            }
        val held = progressed || openedAtMs?.let { nowMs() - it >= HELD_MS } == true
        return ConnectResult(end, progressed, held, failure)
    }

    private fun handshakeEnd(status: Int): StreamEnd =
        when (status) {
            UNAUTHORIZED -> {
                StreamEnd.REFUSED
            }

            FORBIDDEN, MISDIRECTED -> {
                onRejected(status)
                StreamEnd.REJECTED
            }

            else -> {
                StreamEnd.DROPPED
            }
        }

    /** Caches and applies one frame. Returns true when it was the next event. */
    private suspend fun applyFrame(
        text: String,
        state: SessionScreenState,
        commit: suspend (SessionScreenState) -> Unit,
    ): Boolean {
        val event =
            try {
                protocolJson.decodeFromString(Event.serializer(), text)
            } catch (_: IllegalArgumentException) {
                // Not even an envelope: its seq is unknown, so the log cannot continue past it on this socket.
                throw StreamBroken(StreamEnd.DROPPED)
            }
        return when (val reduction = applying(event) { SessionReducer.reduce(state, event) }) {
            is Reduction.Applied -> {
                applying(event) {
                    store.append(event)
                    commit(reduction.state)
                }
                onApplied(event)
                true
            }

            is Reduction.Ignored -> {
                false
            }

            is Reduction.Gap -> {
                throw StreamBroken(StreamEnd.GAP)
            }
        }
    }

    /**
     * Runs [block] for [event], turning anything it throws but cancellation into a [StreamEnd.FAILED] on that event,
     * so the stream can tell an event that cannot be applied from a socket that broke.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops an event from applying, the stream counts it the same way.
    private inline fun <T> applying(
        event: Event,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            throw StreamBroken(StreamEnd.FAILED, FailedApply(event.seq, failed))
        }

    /** Waits the longest backoff, keeping the current link state, or less if the network comes back. */
    private suspend fun waitLongest() {
        withTimeoutOrNull(backoff.delayFor(LONGEST_BACKOFF)) {
            conditions.networkAvailable.first { !it }
            conditions.networkAvailable.first { it }
        }
    }

    /** Says the link is down, then waits out [wait], or until the network comes back, whichever is first. */
    private suspend fun waitToRetry(
        wait: Duration,
        watch: SocketWatch,
    ) {
        val network = conditions.networkAvailable
        if (!network.value) {
            link.value = ConnectionState.Offline(retryAtMs = null)
            watch.down()
            network.first { it }
            return
        }
        link.value = ConnectionState.Offline(nowMs() + wait.inWholeMilliseconds)
        watch.down()
        withTimeoutOrNull(wait) {
            network.first { !it }
            network.first { it }
        }
    }

    private fun connectionFor(
        paired: BridgeCredentials?,
        state: ConnectionState,
    ): ConnectionState = if (paired == null) ConnectionState.NotPaired else state

    private fun <T> CommandResult<T>.noting(): CommandResult<T> =
        also {
            if (credentials.value == null) return@also
            if (it == CommandResult.Unauthorized) link.value = ConnectionState.Unauthorized
            if (it is CommandResult.Failed && it.code == AuthErrorCodes.IDENTITY_MISMATCH) {
                link.value = ConnectionState.IdentityRefused
            }
        }

    private class FetchedSummaries(
        val baseUrl: String,
        val polled: PolledSummaries,
    )

    private class Flight(
        val baseUrl: String?,
        val answer: CompletableDeferred<CommandResult<List<SessionSummary>>>,
    )

    private enum class StreamEnd { DROPPED, GAP, REFUSED, REJECTED, IDENTITY, FAILED }

    /** The event at [seq] failed to apply, with what it threw. */
    private class FailedApply(
        val seq: Long,
        val thrown: Throwable,
    )

    /** Counts how many times in a row one event failed to apply. */
    private class FailingEvent {
        private var seq = -1L
        private var times = 0

        /** The event at [failedSeq] failed again. Returns how many times in a row it has failed. */
        fun again(failedSeq: Long): Int {
            times = if (failedSeq == seq) times + 1 else 1
            seq = failedSeq
            return times
        }
    }

    /** What one session's socket loop tells a [CatchUpHold], beside the states it commits. */
    private interface SocketWatch {
        /** The socket opened or delivered a frame. */
        fun heard() = Unit

        /** The socket ended, for any reason. */
        fun closed() = Unit

        /** The link is down, and the screen now says so. */
        suspend fun down() = Unit

        object None : SocketWatch
    }

    /**
     * @property progressed the socket applied at least one event.
     * @property held the socket progressed or stayed open for [HELD_MS], so it worked before it broke.
     * @property failure the event that failed to apply, when [end] is [StreamEnd.FAILED].
     */
    private data class ConnectResult(
        val end: StreamEnd,
        val progressed: Boolean,
        val held: Boolean,
        val failure: FailedApply? = null,
    )

    private class StreamBroken(
        val end: StreamEnd,
        val failure: FailedApply? = null,
    ) : Exception()

    private companion object {
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val MISDIRECTED = 421

        // A socket open this long worked: one that opens and drops at once does not earn a quiet retry.
        const val HELD_MS = 5_000L

        // Backoff caps the attempt itself, so any attempt this high waits the longest.
        const val LONGEST_BACKOFF = Int.MAX_VALUE / 2

        // Only for a bridge without GET /sessions/{id}/events. It replays straight from its log, so a second and a
        // half of silence on an open socket most likely means the replay is over. Best effort: a slow link can
        // pause longer, and the rest then arrives live.
        val QUIET_SOCKET = 1_500.milliseconds

        // How long a session's shared flow, and its socket, outlive the last collector, so a screen that comes straight
        // back, as after a configuration change, finds it running.
        val LIVE_STOP = 5.seconds

        // How long a catch-up with the chat on screen may hold what comes next. Past it, the socket replays the rest
        // as it comes, so a card you wait for, such as an opened port's preview, does not wait out a slow request.
        val REHOLD_LIMIT = 1_500.milliseconds

        // A load that answers sooner shows no spinner at all, only the chat (ADR 0022).
        val PROGRESS_DELAY = 150.milliseconds

        // An event that fails this often in a row is reported, and then tried less often.
        const val APPLY_ATTEMPTS = 3

        // How often an event that failed to apply for a reason other than the cache is tried again. It will most
        // likely fail again, but a stuck chat must not stay stuck if it does not.
        val STUCK_RETRY = 60.seconds
    }
}

/** One session's shared flow, opened for pairing [generation]. It holds no token, so printing it leaks none. */
internal data class LiveKey(
    val sessionId: String,
    val generation: Int,
)

/** The credentials the app is paired with, and which change of them this is. */
private class Pairing(
    val generation: Int,
    val credentials: BridgeCredentials?,
)

/** `wss://…/events?session=<id>&after=<seq>` for the bridge at [baseUrl]. */
internal fun eventsUrl(
    baseUrl: String,
    sessionId: String,
    afterSeq: Long,
): String = baseUrl.replaceFirst("https://", "wss://") + "/events?session=${segment(sessionId)}&after=$afterSeq"

/**
 * One `GET /sessions/summaries` answer, as [SyncingSessionRepository.latestSummaries] holds it.
 *
 * @property summaries every session your server lists, with its `last_seq` and `updated_at_ms`.
 * @property fetchedAtMs when the request for this answer was sent, in milliseconds since the Unix epoch. The list
 *   is at least this new.
 */
data class PolledSummaries(
    val summaries: List<SessionSummary>,
    val fetchedAtMs: Long,
)
