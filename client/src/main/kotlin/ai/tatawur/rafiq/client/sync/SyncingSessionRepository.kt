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
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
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
 * - [session] folds the cached events, then holds a socket open while the app is in the foreground. Each
 *   event is cached before it is applied, and every reconnect resumes after the newest applied `seq`
 *   (ADR 0005). A gap in `seq` reconnects at once and replays what was missed.
 * - [openSession] is [session] for the session's view: it shows a loading state, loads the history in one
 *   request, shows it in one state, and then opens the socket.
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
 */
@Suppress("LongParameterList", "TooManyFunctions") // Separate ports keep test fakes plain; one socket loop's steps.
class SyncingSessionRepository(
    http: HttpTransport,
    private val source: EventSource,
    private val store: EventStore,
    private val conditions: AppConditions,
    private val credentials: StateFlow<BridgeCredentials?>,
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher,
    private val nowMs: () -> Long,
    random: Random = Random.Default,
    private val pollInterval: Duration = 5.seconds,
    private val onApplied: (Event) -> Unit = {},
    private val onRejected: (status: Int) -> Unit = {},
) : SessionRepository {
    private val api = BridgeApi(http) { credentials.value }
    private val backoff = Backoff(random)
    private val link = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    private val folds = SessionFolds(store, credentials.value?.baseUrl)
    private val opening = OpenSessions()
    private val prefetcher =
        BacklogPrefetcher(
            folds,
            opening,
            store,
            load = ::loadQuietly,
            nowMs = nowMs,
            firstWaitMs = (pollInterval * 2).inWholeMilliseconds,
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
        scope.launch(work) { whileAllowed { _ -> prefetchWhileListed() } }
    }

    /**
     * Loads in the background after each list answer, while the session list is on screen. An answer older than one
     * poll interval, as the one left from before the app went to the background, starts nothing.
     */
    private suspend fun prefetchWhileListed() {
        listViews.map { it > 0 }.distinctUntilChanged().collectLatest { listed ->
            if (!listed) return@collectLatest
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

    override fun session(sessionId: String): Flow<SessionScreenState> =
        channelFlow {
            var state = folds.current(sessionId, credentials.value?.baseUrl)
            send(state)
            whileAllowed { paired ->
                counted {
                    stream(paired, { state }, SocketWatch.None) { next ->
                        state = next
                        folds.put(next, paired.baseUrl)
                        send(next)
                    }
                }
            }
        }.flowOn(work)

    /**
     * [session] behind a [CatchUpHold], for the session's view (ADR 0020, ADR 0022). It starts from the session's
     * kept fold, so the cached history is not folded again, and always asks your server what is new with
     * `GET /sessions/{id}/events` before it shows anything: a chat is drawn only once it is known to be current. It
     * caches and folds the answer, shows it once, and only then opens the socket for what comes next. The loading
     * state has no spinner for its first [PROGRESS_DELAY], so a quick answer shows none. Without the history in
     * hand, because the bridge predates the route or could not be reached, the socket replays it instead and the
     * view still sees one state: when the socket has been quiet for [QUIET_SOCKET], or when the link goes down and
     * the cache is all there is (ADR 0020).
     */
    override fun openSession(sessionId: String): Flow<SessionLoad> =
        channelFlow {
            opening.enter(sessionId)
            try {
                showSession(sessionId)
            } finally {
                opening.leave(sessionId)
            }
        }.flowOn(work)

    @Suppress("LongMethod") // One session view's load and socket, kept in one place so their order reads plainly.
    private suspend fun ProducerScope<SessionLoad>.showSession(sessionId: String) {
        var state = folds.current(sessionId, credentials.value?.baseUrl)
        val hold = CatchUpHold(state)
        // The socket loop and the quiet timer both report to the hold.
        val lock = Mutex()

        suspend fun show(next: SessionLoad?) {
            if (next != null) send(next)
        }
        if (credentials.value == null) {
            show(hold.release())
        } else {
            show(hold.first())
            launch {
                delay(PROGRESS_DELAY)
                lock.withLock { show(hold.slow()) }
            }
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
        whileAllowed { paired ->
            counted {
                val commit: suspend (SessionScreenState) -> Unit = { next ->
                    state = next
                    folds.put(next, paired.baseUrl)
                    lock.withLock { show(hold.applied(next)) }
                }
                if (hold.holding) {
                    link.value = ConnectionState.Connecting
                    val complete =
                        folds.inView(sessionId) {
                            // A background load may have cached part of the history before this view stopped it.
                            val loaded = folds.current(sessionId, paired.baseUrl)
                            if (loaded.lastSeq > state.lastSeq) commit(loaded)
                            loadBacklog(state, confirm = true, commit = commit) == Loaded.COMPLETE
                        }
                    if (complete) lock.withLock { show(hold.release()) }
                }
                stream(paired, { state }, watch, commit)
            }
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

    /**
     * Loads the history after [start] in as few requests as the bridge allows. Each answer is folded, cached in one
     * write, and passed to [commit] as one state, so nothing reaches the view before it is cached (ADR 0005) and
     * the phone never holds more than one state per answer. The socket's replay picks up from the last committed
     * state when this ends short of [Loaded.COMPLETE].
     *
     * With [confirm], the first request starts one event early, at `start.lastSeq`, and that event must match the
     * cached one ([continuesCache]). If it does not, your server's log for the session is not the one the cache
     * holds, as after its history was reset: the cache and fold of the session are dropped. With [reload] the
     * history then loads from the start; without it the load ends there, and the view loads it when you open it.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount") // One loop over pages, with one exit per way it can end.
    private suspend fun loadBacklog(
        start: SessionScreenState,
        confirm: Boolean,
        quiet: Boolean = false,
        reload: Boolean = true,
        commit: suspend (SessionScreenState) -> Unit,
    ): Loaded {
        val sessionId = start.sessionId
        var state = start
        var askAfter = if (confirm) (start.lastSeq - 1).coerceAtLeast(0) else start.lastSeq
        while (true) {
            val answer = api.backlog(sessionId, askAfter).let { if (quiet) it else it.noting() }
            if (answer == CommandResult.NotFound) return Loaded.NOT_FOUND
            val page = (answer as? CommandResult.Ok)?.value ?: return Loaded.INCOMPLETE
            // Null when the page cannot tell: an empty page with more to come.
            val continues = if (askAfter < state.lastSeq) continuesCache(sessionId, askAfter, page) else true
            if (continues == null) return Loaded.INCOMPLETE
            if (!continues) {
                forgetSession(sessionId)
                if (!reload) return Loaded.INCOMPLETE
                state = SessionScreenState(sessionId)
                commit(state)
                askAfter = 0
                continue
            }
            val folded = foldAnswer(state, page.events)
            store.appendAll(folded.applied)
            folded.applied.forEach(onApplied)
            if (folded.applied.isNotEmpty()) commit(folded.state)
            state = folded.state
            when {
                folded.gap -> return Loaded.INCOMPLETE

                !page.more -> return Loaded.COMPLETE

                // An answer that moved nothing would ask the same question forever.
                folded.applied.isEmpty() -> return Loaded.INCOMPLETE
            }
            askAfter = state.lastSeq
        }
    }

    /**
     * A background load of [sessionId] after [afterSeq] (ADR 0022). A session with a kept fold there folds the answer
     * into it. Any other is only cached: its history is folded when you open it. A load that moved nothing, although
     * the list said there was more, counts as [Loaded.INCOMPLETE].
     */
    private suspend fun loadQuietly(
        sessionId: String,
        afterSeq: Long,
    ): Loaded {
        val pairing = credentials.value?.baseUrl
        val kept = folds.peek(sessionId)?.takeIf { it.lastSeq == afterSeq } ?: return cacheBacklog(sessionId, afterSeq)
        val loaded = loadBacklog(kept, confirm = true, quiet = true, reload = false) { folds.put(it, pairing) }
        val moved = (folds.peek(sessionId)?.lastSeq ?: afterSeq) > afterSeq
        return if (loaded == Loaded.COMPLETE && !moved) Loaded.INCOMPLETE else loaded
    }

    /**
     * Caches the history of [sessionId] after [afterSeq] without folding it, for [loadQuietly]. Like the view's load,
     * it asks from one event early and checks that event against the cache. On a mismatch it drops the session's
     * cache and leaves the history for the view to load when you open it.
     */
    @Suppress("ReturnCount") // One loop over pages, with one exit per way it can end.
    private suspend fun cacheBacklog(
        sessionId: String,
        afterSeq: Long,
    ): Loaded {
        var after = afterSeq
        var askAfter = (afterSeq - 1).coerceAtLeast(0)
        while (true) {
            val answer = api.backlog(sessionId, askAfter)
            if (answer == CommandResult.NotFound) return Loaded.NOT_FOUND
            val page = (answer as? CommandResult.Ok)?.value ?: return Loaded.INCOMPLETE
            val continues = askAfter == after || continuesCache(sessionId, askAfter, page) == true
            if (!continues) {
                // An empty page with more to come says nothing. Anything else means the log was reset.
                if (page.events.isNotEmpty() || !page.more) forgetSession(sessionId)
                return Loaded.INCOMPLETE
            }
            val fresh = page.events.filter { it.sessionId == sessionId && it.seq > after }
            if (fresh.isEmpty()) return Loaded.INCOMPLETE
            store.appendAll(fresh)
            fresh.forEach(onApplied)
            if (!page.more) return Loaded.COMPLETE
            after = fresh.last().seq
            askAfter = after
        }
    }

    /**
     * Whether [page], asked for the events after [askedAfter], one before the cache's last, continues the cached log
     * of [sessionId]: its first event must be the cached one. Null when the page cannot tell, being empty with more
     * to come. A complete empty page means your server has no such event, so the log is not the cached one.
     */
    private suspend fun continuesCache(
        sessionId: String,
        askedAfter: Long,
        page: SessionBacklog,
    ): Boolean? {
        val overlap = page.events.firstOrNull()
        return when {
            overlap == null && page.more -> null
            overlap == null -> false
            else -> overlap == store.eventsPage(sessionId, askedAfter, limit = 1).firstOrNull()
        }
    }

    /** Drops the cached history and fold of [sessionId], whose log on your server is not the one cached. */
    private suspend fun forgetSession(sessionId: String) {
        store.forgetSession(sessionId)
        folds.forget(sessionId)
    }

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

    /** Runs [block] while the app is in the foreground and paired, restarting it when the pairing changes. */
    private suspend fun whileAllowed(block: suspend (BridgeCredentials) -> Unit) {
        combine(conditions.foreground, credentials) { foreground, paired -> paired.takeIf { foreground } }
            .distinctUntilChanged()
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

    /** Keeps one session's socket going until cancelled or the token is refused. */
    private suspend fun stream(
        paired: BridgeCredentials,
        current: () -> SessionScreenState,
        watch: SocketWatch,
        commit: suspend (SessionScreenState) -> Unit,
    ) {
        var attempt = 0
        var quietRetry = false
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
        return ConnectResult(end, progressed, held)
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
        return when (val reduction = SessionReducer.reduce(state, event)) {
            is Reduction.Applied -> {
                store.append(event)
                commit(reduction.state)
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

    private enum class StreamEnd { DROPPED, GAP, REFUSED, REJECTED, IDENTITY }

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
     */
    private data class ConnectResult(
        val end: StreamEnd,
        val progressed: Boolean,
        val held: Boolean,
    )

    private class StreamBroken(
        val end: StreamEnd,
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

        // A load that answers sooner shows no spinner at all, only the chat (ADR 0022).
        val PROGRESS_DELAY = 150.milliseconds
    }
}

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
