package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EarlierHistory
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.EchoState
import ai.tatawur.rafiq.client.NoticeDetail
import ai.tatawur.rafiq.client.NoticeKind
import ai.tatawur.rafiq.client.PRESUMED_LOST
import ai.tatawur.rafiq.client.PixelSize
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.roomFor
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.LinkTarget
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ApprovalOption
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.OpenPort
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.SendRefusal
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A session repository for view model tests: it records what the view model asks for and answers as told. */
internal class FakeSessionRepository(
    initial: SessionScreenState,
) : SessionRepository {
    val screen = MutableStateFlow(initial)
    var promptResult: CommandResult<Unit> = CommandResult.Ok(Unit)
    var approveResult: CommandResult<Unit> = CommandResult.Ok(Unit)
    val answered = mutableListOf<String>()
    val prompts = mutableListOf<String>()
    val clientIds = mutableListOf<String?>()
    val promptImageIds = mutableListOf<List<String>>()
    var uploadResult: CommandResult<UploadedImage> = CommandResult.Ok(UploadedImage("img-1", "image/png", 3, 1))
    val uploads = mutableListOf<ByteArray>()
    var openPortResult: CommandResult<PortOpen> = CommandResult.NotFound
    val openPortResults = ArrayDeque<CommandResult<PortOpen>>()

    // Answers held until the test completes them, one per call, before openPortResults.
    val openPortGates = ArrayDeque<CompletableDeferred<CommandResult<PortOpen>>>()
    val openedPorts = mutableListOf<Int>()
    var closeResult: CommandResult<Unit> = CommandResult.Ok(Unit)
    val closedPreviews = mutableListOf<String>()

    val link = MutableStateFlow<ConnectionState>(ConnectionState.Live)
    override val connection: StateFlow<ConnectionState> = link

    override fun sessions(): Flow<List<SessionListItem>> =
        screen.map { state -> listOfNotNull(state.session?.let { SessionListItem(it, null, state.openApprovals) }) }

    override fun session(sessionId: String): Flow<SessionScreenState> = screen

    // What openSession gives instead of [screen], when set: for a test that needs updates to queue, as they do
    // in the repository's buffered flow.
    var loads: Flow<SessionLoad>? = null

    override fun openSession(sessionId: String): Flow<SessionLoad> = loads ?: super.openSession(sessionId)

    // Each read of an earlier conversation waits for this answer, when set. A read that was stopped is counted.
    var earlierAnswer: CompletableDeferred<Unit>? = null
    var earlierItems: List<TimelineItem> = emptyList()
    var earlierReadsStopped = 0
    var earlierReadsStarted = 0

    override suspend fun earlierConversation(
        state: SessionScreenState,
        threadId: String,
    ): EarlierHistory {
        earlierReadsStarted++
        try {
            earlierAnswer?.await()
        } catch (stopped: CancellationException) {
            earlierReadsStopped++
            throw stopped
        }
        return EarlierHistory(
            threadId,
            state.conversationStarts.getValue(threadId),
            mapOf(threadId to earlierItems),
            notShown = 0,
            hasOlder = earlierHasOlder,
            untilSeq = earlierUntilSeq ?: state.conversationStarts.getValue(threadId),
        )
    }

    // The first read says whether older items are left. A page read runs [onPageRead], waits for [pageAnswer], when
    // set, and gives what [pageWindow] makes of the window it was given: by default [pageItems] as the whole new
    // window. A page read that was stopped is counted.
    var earlierHasOlder = false
    var earlierUntilSeq: Long? = null
    var pageAnswer: CompletableDeferred<Unit>? = null
    var pageItems: List<TimelineItem> = emptyList()
    var pageReadsStopped = 0
    var onPageRead: () -> Unit = {}
    var pageWindow: (EarlierHistory) -> EarlierHistory = {
        it.copy(timelines = mapOf(it.threadId to pageItems), hasOlder = false)
    }

    // How many page reads started, counted where the window makes room for the page, which comes first.
    var pageReadsStarted = 0

    override suspend fun earlierRoom(
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory {
        pageReadsStarted++
        return window.roomFor(page)
    }

    override suspend fun earlierPage(
        state: SessionScreenState,
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory {
        onPageRead()
        try {
            pageAnswer?.await()
        } catch (stopped: CancellationException) {
            pageReadsStopped++
            throw stopped
        }
        return pageWindow(window)
    }

    override suspend fun agents(): CommandResult<List<String>> = CommandResult.Ok(emptyList())

    override suspend fun createSession(
        agent: String,
        projectPath: String,
        title: String?,
        modeId: String?,
    ): CommandResult<Session> = CommandResult.NotFound

    override suspend fun setMode(
        sessionId: String,
        modeId: String,
    ): CommandResult<Unit> = CommandResult.NotFound

    override suspend fun projects(): CommandResult<ProjectsOverview> = CommandResult.NotFound

    override suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing> = CommandResult.NotFound

    override suspend fun prompt(
        sessionId: String,
        text: String,
        clientId: String?,
        imageIds: List<String>,
    ): CommandResult<Unit> {
        prompts += text
        clientIds += clientId
        promptImageIds += imageIds
        return promptResult
    }

    override suspend fun uploadImage(
        sessionId: String,
        bytes: ByteArray,
        mimeType: String,
    ): CommandResult<UploadedImage> {
        uploads += bytes
        return uploadResult
    }

    override suspend fun cancel(
        sessionId: String,
        threadId: String,
    ): CommandResult<Unit> = CommandResult.Ok(Unit)

    override suspend fun approve(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>?,
    ): CommandResult<Unit> {
        answered += approvalId
        return approveResult
    }

    override suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview> = CommandResult.NotFound

    override suspend fun installHooks(
        sessionId: String,
        previewHash: String,
        addGitExclude: Boolean,
    ): CommandResult<Unit> = CommandResult.NotFound

    override suspend fun removeHooks(
        sessionId: String,
        previewHash: String,
    ): CommandResult<Unit> = CommandResult.NotFound

    override suspend fun terminalHistory(
        sessionId: String,
        window: Int?,
        lines: Int,
    ): CommandResult<TerminalHistory> = CommandResult.NotFound

    override suspend fun postAuthCallback(
        authId: String,
        url: String,
    ): CommandResult<AuthCallbackResponse> = CommandResult.NotFound

    override suspend fun openPort(
        sessionId: String,
        port: Int,
    ): CommandResult<PortOpen> {
        openedPorts += port
        return openPortGates.removeFirstOrNull()?.await() ?: openPortResults.removeFirstOrNull() ?: openPortResult
    }

    override suspend fun closePreview(previewId: String): CommandResult<Unit> {
        closedPreviews += previewId
        return closeResult
    }

    /** The sign-ins asked of your server, by URL. */
    val signIns = mutableListOf<String>()

    override suspend fun startSignIn(
        sessionId: String,
        url: String,
    ): CommandResult<SignInStart> {
        signIns += url
        return CommandResult.NotFound
    }

    override suspend fun openPreview(
        previewId: String,
        path: String,
    ): CommandResult<PreviewOpenResponse> = CommandResult.NotFound
}

/** A session with a main thread and one working subagent, as the view model tests start from. */
internal fun testScreen(
    mainStatus: AgentState = AgentState.DONE,
    approvals: List<ApprovalCard> = emptyList(),
    inTmux: Boolean = false,
) = SessionScreenState(
    sessionId = "s-1",
    session =
        Session("s-1", "claude-code", "/srv/weather-app", "weather-app", mainStatus, 0, 0, terminal = inTmux),
    threads =
        listOf(
            ThreadTab("t-main", null, ThreadKind.MAIN, "Main", mainStatus, approvals.size),
            ThreadTab("t-help", "t-main", ThreadKind.SUBAGENT, "Test writer", AgentState.WORKING, 0),
        ),
    openApprovals = approvals,
)
