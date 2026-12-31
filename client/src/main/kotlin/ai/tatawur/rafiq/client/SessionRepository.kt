package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/**
 * What the screens use to read and steer sessions. The app's data layer implements it over Room,
 * OkHttp and the bridge's routes. Screens never talk to the network or the cache directly.
 *
 * Every flow starts with the cached state, so the screens show the last known state with no connection.
 */
@Suppress("TooManyFunctions") // The screens' one door to the bridge: each function is one route.
interface SessionRepository {
    /** The link to the paired bridge. */
    val connection: StateFlow<ConnectionState>

    /** All sessions, newest update first. Refreshed from `GET /sessions/summaries` while collected. */
    fun sessions(): Flow<List<SessionListItem>>

    /**
     * When the list [sessions] last had from your server was asked for, in milliseconds since the Unix epoch. Null
     * until the first answer since the app started or was paired again, so the screen can leave out a time it does
     * not have.
     */
    val listUpdatedAtMs: StateFlow<Long?>
        get() = NEVER_UPDATED

    /**
     * Asks your server for the list now, for pull to refresh, and returns once the answer is in or the call failed.
     * Collectors of [sessions] get the new list. A repository with nothing to fetch answers at once.
     */
    suspend fun refresh(): CommandResult<Unit> = CommandResult.Ok(Unit)

    /**
     * One session's state, for what follows the session beside its view, such as a browser waiting for a card. While
     * collected, the repository keeps that session's socket open, resumes it after the cached `lastSeq` on every
     * reconnect, and caches each event before applying it. A repository that loads before it shows, as
     * [openSession] does, gives the states from once it is ready, and shares one socket with [openSession].
     */
    fun session(sessionId: String): Flow<SessionScreenState>

    /**
     * One session for its view: [SessionLoad.Loading] while the history the cache is missing loads, then
     * [SessionLoad.Ready] once with the loaded state, and live after that. A repository with nothing to load
     * reports every state of [session] as ready.
     */
    fun openSession(sessionId: String): Flow<SessionLoad> = session(sessionId).map { SessionLoad.Ready(it) }

    /**
     * The earlier conversations of [threadId] in [state], for its open "Earlier conversation" row. The state keeps
     * only the current conversation, so they are read back from the cache (ADR 0023). Never throws: a cache that
     * cannot be read gives no items, with every message counted as not shown. A repository with no cache gives that.
     */
    suspend fun earlierConversation(
        state: SessionScreenState,
        threadId: String,
    ): EarlierHistory =
        EarlierHistory(
            threadId = threadId,
            start = state.conversationStarts[threadId] ?: 0,
            timelines = emptyMap(),
            notShown = state.earlier[threadId]?.messages ?: 0,
        )

    /**
     * [window] with room made for one more page read the way [page] goes: see [roomFor]. It walks the whole window,
     * so a repository runs it off the main thread.
     */
    suspend fun earlierRoom(
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory = window.roomFor(page)

    /**
     * [window], an open earlier conversation of [state] as [earlierConversation] or this gave it, moved by one page
     * the way [page] says: older items read at its top for "Load older", or newer ones at its end for "Load newer".
     * The window lets go of its far end to stay within the phone's memory (ADR 0023), unless [window] already made
     * room with [roomFor]. Never throws: a cache that cannot be read gives [window] with [EarlierHistory.failed] set.
     * A repository with no cache gives [window] as it is.
     */
    suspend fun earlierPage(
        state: SessionScreenState,
        window: EarlierHistory,
        page: EarlierPage,
    ): EarlierHistory = window

    /** The agents the bridge can start, for "New session". */
    suspend fun agents(): CommandResult<List<String>>

    /**
     * Starts a session. A null [title] lets the bridge name it. A null [modeId] starts it in your server's
     * default permission mode for the agent.
     */
    suspend fun createSession(
        agent: String,
        projectPath: String,
        title: String?,
        modeId: String? = null,
    ): CommandResult<Session>

    /** Switches the session's permission mode. The new mode arrives as a `session_updated` event. */
    suspend fun setMode(
        sessionId: String,
        modeId: String,
    ): CommandResult<Unit>

    /** Recent project folders on your server and the roots you may browse, for "New session". */
    suspend fun projects(): CommandResult<ProjectsOverview>

    /**
     * The folders directly inside [path] on your server. A path outside the roots fails with
     * `outside_project_roots`, and one that is not a folder comes back as [CommandResult.NotFound].
     */
    suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing>

    /**
     * Sends a prompt to the session's main thread, with the images [imageIds] names from [uploadImage]. The bridge
     * logs it as a user message, so the screen shows it when that event arrives. For a session in tmux the bridge
     * also sends `prompt_delivery` events carrying [clientId], until the agent has the prompt.
     */
    suspend fun prompt(
        sessionId: String,
        text: String,
        clientId: String? = null,
        imageIds: List<String> = emptyList(),
    ): CommandResult<Unit>

    /**
     * Uploads one image of type [mimeType] to your server for the session's next [prompt]. Your server keeps it for a
     * day and checks its type from the bytes.
     */
    suspend fun uploadImage(
        sessionId: String,
        bytes: ByteArray,
        mimeType: String,
    ): CommandResult<UploadedImage>

    /** What installing or removing the reader's hooks in the session's project would write. Writes nothing. */
    suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview>

    /**
     * Installs the reader's hooks in the session's project, exactly as the preview with [previewHash] showed.
     * Called only after you tap to agree.
     */
    suspend fun installHooks(
        sessionId: String,
        previewHash: String,
        addGitExclude: Boolean,
    ): CommandResult<Unit>

    /** Removes the reader's hooks from the session's project, as the preview with [previewHash] showed. */
    suspend fun removeHooks(
        sessionId: String,
        previewHash: String,
    ): CommandResult<Unit>

    /**
     * Read-only scrollback of the pane in tmux window [window] of the session, at most [lines] lines.
     * Reading it never changes the window, its size or what the desk sees.
     */
    suspend fun terminalHistory(
        sessionId: String,
        window: Int?,
        lines: Int,
    ): CommandResult<TerminalHistory>

    /** Stops the current turn on a thread. */
    suspend fun cancel(
        sessionId: String,
        threadId: String,
    ): CommandResult<Unit>

    /**
     * Answers an approval with one of its option ids. The card stays until `approval_resolved`
     * arrives, so a lost answer is never shown as answered.
     *
     * @param answers each question's answer, sent with [ai.tatawur.rafiq.protocol.QUESTION_ANSWERS_OPTION] for
     *   an approval with questions. Null otherwise.
     */
    suspend fun approve(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>? = null,
    ): CommandResult<Unit>

    /**
     * Hands the final localhost redirect [url] of sign-in [authId] to your server, which sends it once to the tool
     * waiting there. The answer carries only the tool's HTTP status. The card goes away when `auth_resolved`
     * arrives.
     */
    suspend fun postAuthCallback(
        authId: String,
        url: String,
    ): CommandResult<AuthCallbackResponse>

    /**
     * A one-time address for preview [previewId], to load in the preview browser right away. The preview's own URL
     * does not work without it. Once in, the preview lands at [path], a path and optional query on the preview's
     * origin (see [ai.tatawur.rafiq.client.web.previewPath]).
     */
    suspend fun openPreview(
        previewId: String,
        path: String = ROOT_PATH,
    ): CommandResult<PreviewOpenResponse>

    /**
     * Asks your server for a preview of [port], one of the session's open ports. Nothing takes a preview slot until
     * this is called. When every slot is busy the answer is [PortOpen.SlotsBusy], and nothing was closed: the screen
     * asks you which preview to [closePreview] first. A port the session no longer listens on is
     * [CommandResult.NotFound].
     */
    suspend fun openPort(
        sessionId: String,
        port: Int,
    ): CommandResult<PortOpen>

    /** Ends preview [previewId] now and frees its slot. Ending one that already ended succeeds too. */
    suspend fun closePreview(previewId: String): CommandResult<Unit>

    /**
     * Asks your server to start the sign-in at [url], a link you tapped in the session whose `redirect_uri` is a
     * loopback address. On [SignInStart.Started] an `auth_required` event follows and the sign-in browser opens on
     * it. [url] may carry the flow's state, so it is never logged.
     */
    suspend fun startSignIn(
        sessionId: String,
        url: String,
    ): CommandResult<SignInStart>

    /**
     * Learns from the result of a bridge call made outside this repository, such as a file read: a refused
     * token or Tailscale login then shows in [connection] as it does for the repository's own calls.
     */
    fun noteResult(result: CommandResult<*>) {}
}

/** What [SessionRepository.openPort] got. */
sealed interface PortOpen {
    /** The port has a preview now. Open it with [SessionRepository.openPreview] on its id. */
    data class Opened(
        val preview: PortPreviewResponse,
    ) : PortOpen

    /** Every slot holds a preview, listed in [previews]. Nothing was opened or closed. */
    data class SlotsBusy(
        val previews: List<BusyPreview>,
    ) : PortOpen
}

/** What [SessionRepository.startSignIn] got. */
sealed interface SignInStart {
    /** Your server appended `auth_required` with [authId]. */
    data class Started(
        val authId: String,
    ) : SignInStart

    /** Your server would not start it, for [refusal]. Nothing was appended. */
    data class Refused(
        val refusal: SignInRefusal,
    ) : SignInStart
}

/** The state of the app's link to the paired bridge. */
sealed interface ConnectionState {
    /** No bridge is paired yet. */
    data object NotPaired : ConnectionState

    data object Connecting : ConnectionState

    /** The socket is open and streaming. */
    data object Live : ConnectionState

    /**
     * The bridge cannot be reached. The screens show cached state.
     *
     * @property retryAtMs when the next attempt starts, in milliseconds since the Unix epoch, or null
     *   when the app waits for the network to come back.
     */
    data class Offline(
        val retryAtMs: Long?,
    ) : ConnectionState

    /** The bridge refused the device token. The user has to pair again. */
    data object Unauthorized : ConnectionState

    /**
     * Your server accepts only its owner's Tailscale login, and this phone reached it signed in as someone
     * else. The pairing and token stay: signing the phone in to your own tailnet fixes it.
     */
    data object IdentityRefused : ConnectionState
}

private val NEVER_UPDATED: StateFlow<Long?> = MutableStateFlow<Long?>(null).asStateFlow()

/** The outcome of a call to the bridge. Screens branch on the kind, never on message text. */
sealed interface CommandResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : CommandResult<T>

    /** A turn is already running (409). */
    data object Busy : CommandResult<Nothing>

    /** The approval was already answered or went away (409 `approval_gone`). */
    data object Gone : CommandResult<Nothing>

    data object NotFound : CommandResult<Nothing>

    /** No connection. Nothing was sent. */
    data object Offline : CommandResult<Nothing>

    /** The bridge refused the device token (401). */
    data object Unauthorized : CommandResult<Nothing>

    /**
     * Your server is rate limiting this kind of call (429).
     *
     * @property retryAfterMs how long your server asked the app to wait, or null when it did not say.
     */
    data class RateLimited(
        val retryAfterMs: Long?,
    ) : CommandResult<Nothing>

    /** Any other error, with the bridge's error code and message. */
    data class Failed(
        val code: String,
        val message: String,
    ) : CommandResult<Nothing>
}

/** This result without its value, for a caller that keeps only what went wrong. An unexpected Ok becomes Failed. */
internal fun CommandResult<*>.withoutValue(): CommandResult<Nothing> =
    when (this) {
        is CommandResult.Ok -> CommandResult.Failed("unexpected", "Your server answered in an unexpected way.")
        CommandResult.Busy -> CommandResult.Busy
        is CommandResult.RateLimited -> this
        CommandResult.Gone -> CommandResult.Gone
        CommandResult.NotFound -> CommandResult.NotFound
        CommandResult.Offline -> CommandResult.Offline
        CommandResult.Unauthorized -> CommandResult.Unauthorized
        is CommandResult.Failed -> this
    }
