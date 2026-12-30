package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.web.ROOT_PATH
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.AgentInfo
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.api.ApiErrorDetail
import ai.tatawur.rafiq.protocol.api.ApprovalAnswer
import ai.tatawur.rafiq.protocol.api.AuthCallbackRequest
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.CreateSessionRequest
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.HookSetupRequest
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewOpenRequest
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.PromptRequest
import ai.tatawur.rafiq.protocol.api.PushRegistration
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.api.SetModeRequest
import ai.tatawur.rafiq.protocol.api.SignInRefusedError
import ai.tatawur.rafiq.protocol.api.SignInRequest
import ai.tatawur.rafiq.protocol.api.SignInStartResponse
import ai.tatawur.rafiq.protocol.api.SlotsBusyError
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException

/**
 * The bridge's REST routes, with every answer mapped to a [CommandResult]. Screens branch on the
 * result's kind, so the status codes and error codes are read here and nowhere else.
 *
 * @param credentials the paired bridge at the moment of the call, or null when none is paired.
 */
@Suppress("TooManyFunctions") // One function per bridge route, so status codes are read in one place.
class BridgeApi(
    private val http: HttpTransport,
    private val credentials: () -> BridgeCredentials?,
) {
    /** `GET /sessions/summaries`. */
    suspend fun summaries(): CommandResult<List<SessionSummary>> =
        call(HttpMethod.GET, "/sessions/summaries", null, ListSerializer(SessionSummary.serializer()))

    /**
     * `GET /sessions/{id}/events`: the session's stored events after [afterSeq], in one answer. Only a bridge from
     * before this route answers [CommandResult.NotFound]. A session your server does not know, or will not show now,
     * comes back as [CommandResult.Failed] with its code, such as `session_not_found`, so it never reads as a missing
     * route.
     */
    suspend fun backlog(
        sessionId: String,
        afterSeq: Long,
    ): CommandResult<SessionBacklog> {
        val response =
            when (val sent = send(HttpMethod.GET, "/sessions/${segment(sessionId)}/events?after=$afterSeq", null)) {
                is Sent.Answered -> sent.response
                is Sent.NotSent -> return sent.reason
            }
        return when {
            response.status in SUCCESS -> decode(response.body, SessionBacklog.serializer())

            // A 404 with a code is the route's own refusal. Without one, the route is missing: an older server.
            response.status == NOT_FOUND && errorCode(response) != null -> otherNotFound(response)

            else -> failure(response)
        }
    }

    /** `GET /agents`, as the agent ids. */
    suspend fun agents(): CommandResult<List<String>> =
        call(HttpMethod.GET, "/agents", null, ListSerializer(AgentInfo.serializer())).map { agents ->
            agents.map { it.id }
        }

    /** `POST /sessions`. A null [modeId] starts in the bridge's default mode for the agent. */
    suspend fun createSession(
        agent: String,
        projectPath: String,
        title: String?,
        modeId: String? = null,
    ): CommandResult<Session> =
        call(
            HttpMethod.POST,
            "/sessions",
            protocolJson.encodeToString(
                CreateSessionRequest.serializer(),
                CreateSessionRequest(agent, projectPath, title, modeId),
            ),
            Session.serializer(),
        )

    /** `POST /sessions/{id}/mode`. The change arrives as a `session_updated` event. */
    suspend fun setMode(
        sessionId: String,
        modeId: String,
    ): CommandResult<Unit> =
        command(
            "/sessions/${segment(sessionId)}/mode",
            protocolJson.encodeToString(SetModeRequest.serializer(), SetModeRequest(modeId)),
        )

    /** `GET /projects`: recent project folders and the roots you may browse. */
    suspend fun projects(): CommandResult<ProjectsOverview> =
        call(HttpMethod.GET, "/projects", null, ProjectsOverview.serializer())

    /** `GET /projects/folders`: the folders directly inside [path], which must be under a root. */
    suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing> =
        call(HttpMethod.GET, "/projects/folders?path=${segment(path)}", null, ProjectFolderListing.serializer())

    /**
     * `GET /files`: one page of the entries in the folder at [path] of the session's project, relative to the project
     * folder. An empty [path] is the project folder. Pass the last page's `next_cursor` as [after] for the next.
     */
    suspend fun files(
        sessionId: String,
        path: String = "",
        after: String? = null,
    ): CommandResult<FileListing> {
        val afterParam = after?.let { "&after=${segment(it)}" }.orEmpty()
        return call(
            HttpMethod.GET,
            "/files?session=${segment(sessionId)}&path=${segment(path)}$afterParam",
            null,
            FileListing.serializer(),
        )
    }

    /** `GET /files/content`: the file at [path] of the session's project, relative to the project folder. */
    suspend fun fileContent(
        sessionId: String,
        path: String,
    ): CommandResult<FileContent> =
        call(
            HttpMethod.GET,
            "/files/content?session=${segment(sessionId)}&path=${segment(path)}",
            null,
            FileContent.serializer(),
        )

    /**
     * `GET /git/diff`: what changed in the session's project in [scope]. With [path], relative to the project folder,
     * the patch is for that one file only. A folder outside git fails with
     * [ai.tatawur.rafiq.protocol.api.FileErrorCodes.NOT_A_REPO].
     */
    suspend fun gitDiff(
        sessionId: String,
        scope: DiffScope = DiffScope.HEAD,
        path: String? = null,
    ): CommandResult<GitDiff> {
        val pathParam = path?.let { "&path=${segment(it)}" }.orEmpty()
        return call(
            HttpMethod.GET,
            "/git/diff?session=${segment(sessionId)}&scope=${scope.wireName}$pathParam",
            null,
            GitDiff.serializer(),
        )
    }

    /** `PUT /devices/me/push`: send this phone's pushes to [registration]. */
    suspend fun registerPush(registration: PushRegistration): CommandResult<Unit> =
        command(
            "/devices/me/push",
            protocolJson.encodeToString(PushRegistration.serializer(), registration),
            HttpMethod.PUT,
        )

    /** `DELETE /devices/me/push`: stop pushes to this phone. */
    suspend fun unregisterPush(): CommandResult<Unit> = command("/devices/me/push", "{}", HttpMethod.DELETE)

    /**
     * `POST /sessions/{id}/prompt`, always to the main thread, with the images [imageIds] names from [uploadImage].
     * A session in tmux may refuse with 409 and one of the [ai.tatawur.rafiq.protocol.api.SendRefusal] codes, which
     * comes back as [CommandResult.Failed]. So does an image your server no longer has, with
     * [ai.tatawur.rafiq.protocol.api.ImageErrorCodes.UNKNOWN_IMAGE].
     */
    suspend fun prompt(
        sessionId: String,
        text: String,
        clientId: String? = null,
        imageIds: List<String> = emptyList(),
    ): CommandResult<Unit> =
        command(
            "/sessions/${segment(sessionId)}/prompt",
            protocolJson.encodeToString(
                PromptRequest.serializer(),
                PromptRequest(null, text, clientId, imageIds.takeIf { it.isNotEmpty() }),
            ),
        )

    /**
     * `POST /sessions/{id}/images`: [bytes] as the body, for a later [prompt]. Refusals come back as
     * [CommandResult.Failed] with an [ai.tatawur.rafiq.protocol.api.ImageErrorCodes] code, and too many uploads as
     * [CommandResult.RateLimited].
     */
    suspend fun uploadImage(
        sessionId: String,
        bytes: ByteArray,
        mimeType: String,
    ): CommandResult<UploadedImage> {
        val path = "/sessions/${segment(sessionId)}/images"
        val response =
            when (val result = send(HttpMethod.POST, path, null, FileBody(bytes, mimeType))) {
                is Sent.Answered -> result.response
                is Sent.NotSent -> return result.reason
            }
        // A 404 with a code is this route's own refusal. Without one, the route is missing: an older server.
        val noRoute = response.status == NOT_FOUND && errorCode(response) == null
        return when {
            response.status in SUCCESS -> decode(response.body, UploadedImage.serializer())
            noRoute -> CommandResult.Failed(IMAGES_UNAVAILABLE, OLD_SERVER)
            else -> failure(response)
        }
    }

    /** `GET /sessions/{id}/hooks`: what installing or removing the reader's hooks would write. */
    suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview> =
        call(HttpMethod.GET, "/sessions/${segment(sessionId)}/hooks", null, HookSetupPreview.serializer())

    /** `POST /sessions/{id}/hooks`. A stale [previewHash] fails with [HOOKS_FILE_CHANGED]. */
    suspend fun installHooks(
        sessionId: String,
        previewHash: String,
        addGitExclude: Boolean,
    ): CommandResult<Unit> =
        command(
            "/sessions/${segment(sessionId)}/hooks",
            protocolJson.encodeToString(HookSetupRequest.serializer(), HookSetupRequest(previewHash, addGitExclude)),
        )

    /** `DELETE /sessions/{id}/hooks`. A stale [previewHash] fails with [HOOKS_FILE_CHANGED]. */
    suspend fun removeHooks(
        sessionId: String,
        previewHash: String,
    ): CommandResult<Unit> =
        command(
            "/sessions/${segment(sessionId)}/hooks",
            protocolJson.encodeToString(HookSetupRequest.serializer(), HookSetupRequest(previewHash)),
            HttpMethod.DELETE,
        )

    /**
     * `GET /terminal/history`: read-only scrollback of the pane in [window] of the session, or of the window
     * the bridge shows when [window] is null.
     */
    suspend fun terminalHistory(
        sessionId: String,
        window: Int?,
        lines: Int,
    ): CommandResult<TerminalHistory> {
        val windowParam = window?.let { "&window=$it" }.orEmpty()
        return call(
            HttpMethod.GET,
            "/terminal/history?session=${segment(sessionId)}$windowParam&lines=$lines",
            null,
            TerminalHistory.serializer(),
        )
    }

    /** `POST /sessions/{id}/threads/{threadId}/cancel`. */
    suspend fun cancel(
        sessionId: String,
        threadId: String,
    ): CommandResult<Unit> = command("/sessions/${segment(sessionId)}/threads/${segment(threadId)}/cancel", "{}")

    /** `POST /approvals/{id}`. */
    suspend fun approve(
        approvalId: String,
        optionId: String,
        answers: Map<String, String>? = null,
    ): CommandResult<Unit> =
        command(
            "/approvals/${segment(approvalId)}",
            protocolJson.encodeToString(ApprovalAnswer.serializer(), ApprovalAnswer(optionId, answers)),
        )

    /**
     * `POST /auth/{id}/callback`: hands the final localhost redirect [url] of sign-in [authId] to the bridge, which
     * sends it to the tool waiting on your server. An unknown sign-in comes back as [CommandResult.NotFound], and the
     * other refusals as [CommandResult.Failed] with one of the
     * [ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes].
     */
    suspend fun postAuthCallback(
        authId: String,
        url: String,
    ): CommandResult<AuthCallbackResponse> =
        call(
            HttpMethod.POST,
            "/auth/${segment(authId)}/callback",
            protocolJson.encodeToString(AuthCallbackRequest.serializer(), AuthCallbackRequest(url)),
            AuthCallbackResponse.serializer(),
        )

    /**
     * `POST /previews/{id}/open`: a one-time address that lets this phone into preview [previewId], landing at
     * [path]. The body names the path only when it is not `/`, so a bridge that predates paths sees the same `{}`
     * as before. An unknown preview comes back as [CommandResult.NotFound], and one that ended as
     * [CommandResult.Failed] with [ai.tatawur.rafiq.protocol.api.PreviewErrorCodes.PREVIEW_ENDED].
     */
    suspend fun openPreview(
        previewId: String,
        path: String = ROOT_PATH,
    ): CommandResult<PreviewOpenResponse> {
        val request = PreviewOpenRequest(path.takeUnless { it == ROOT_PATH })
        return call(
            HttpMethod.POST,
            "/previews/${segment(previewId)}/open",
            protocolJson.encodeToString(PreviewOpenRequest.serializer(), request),
            PreviewOpenResponse.serializer(),
        )
    }

    /**
     * `POST /sessions/{id}/ports/{port}/preview`: claims a preview slot for [port]. A 409
     * [PreviewErrorCodes.SLOTS_BUSY] is [PortOpen.SlotsBusy], with the previews that hold the slots. A port the session
     * does not listen on, a 404 [PreviewErrorCodes.PORT_NOT_ELIGIBLE], comes back as [CommandResult.NotFound]. Any
     * other 404, such as a session your server no longer has or a bridge without this route, is
     * [CommandResult.Failed] with its code, so it never reads as a port that went away.
     */
    suspend fun openPort(
        sessionId: String,
        port: Int,
    ): CommandResult<PortOpen> =
        post("/sessions/${segment(sessionId)}/ports/$port/preview", "{}") { response ->
            when {
                response.status in SUCCESS -> {
                    decode(response.body, PortPreviewResponse.serializer()).map { PortOpen.Opened(it) }
                }

                response.status == CONFLICT && errorCode(response) == PreviewErrorCodes.SLOTS_BUSY -> {
                    decode(response.body, SlotsBusyError.serializer()).map { PortOpen.SlotsBusy(it.previews) }
                }

                response.status == NOT_FOUND && errorCode(response) != PreviewErrorCodes.PORT_NOT_ELIGIBLE -> {
                    otherNotFound(response)
                }

                else -> {
                    failure(response)
                }
            }
        }

    /** `POST /previews/{id}/close`: ends the preview now. One that already ended answers 204 too. */
    suspend fun closePreview(previewId: String): CommandResult<Unit> =
        command("/previews/${segment(previewId)}/close", "{}")

    /**
     * `POST /sessions/{id}/sign-in`: starts the redirect sign-in at [url] for the session. A 422
     * [AuthRelayErrorCodes.SIGN_IN_REFUSED] is [SignInStart.Refused] with the reason. [url] goes only in the body, so
     * it is in no request line or log.
     */
    suspend fun startSignIn(
        sessionId: String,
        url: String,
    ): CommandResult<SignInStart> =
        post(
            "/sessions/${segment(sessionId)}/sign-in",
            protocolJson.encodeToString(SignInRequest.serializer(), SignInRequest(url)),
        ) { response ->
            when {
                response.status in SUCCESS -> {
                    decode(response.body, SignInStartResponse.serializer()).map { SignInStart.Started(it.authId) }
                }

                response.status == UNPROCESSABLE && errorCode(response) == AuthRelayErrorCodes.SIGN_IN_REFUSED -> {
                    decode(response.body, SignInRefusedError.serializer()).map { SignInStart.Refused(it.refusal) }
                }

                else -> {
                    failure(response)
                }
            }
        }

    /** Posts [body] to [path] and lets [read] map whatever status came back. */
    private suspend fun <T> post(
        path: String,
        body: String,
        read: (HttpResponse) -> CommandResult<T>,
    ): CommandResult<T> =
        when (val result = send(HttpMethod.POST, path, body)) {
            is Sent.Answered -> read(result.response)
            is Sent.NotSent -> result.reason
        }

    private suspend fun command(
        path: String,
        body: String,
        method: HttpMethod = HttpMethod.POST,
    ): CommandResult<Unit> =
        when (val result = send(method, path, body)) {
            is Sent.Answered -> {
                if (result.response.status in SUCCESS) CommandResult.Ok(Unit) else failure(result.response)
            }

            is Sent.NotSent -> {
                result.reason
            }
        }

    private suspend fun <T> call(
        method: HttpMethod,
        path: String,
        body: String?,
        serializer: KSerializer<T>,
    ): CommandResult<T> =
        when (val result = send(method, path, body)) {
            is Sent.Answered -> {
                if (result.response.status in
                    SUCCESS
                ) {
                    decode(result.response.body, serializer)
                } else {
                    failure(result.response)
                }
            }

            is Sent.NotSent -> {
                result.reason
            }
        }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        body: String?,
        file: FileBody? = null,
    ): Sent {
        val paired = credentials() ?: return Sent.NotSent(CommandResult.Unauthorized)
        return try {
            Sent.Answered(http.execute(HttpRequest(method, paired.baseUrl + path, paired.token, body, file)))
        } catch (_: IOException) {
            Sent.NotSent(CommandResult.Offline)
        }
    }

    private sealed interface Sent {
        data class Answered(
            val response: HttpResponse,
        ) : Sent

        data class NotSent(
            val reason: CommandResult<Nothing>,
        ) : Sent
    }

    companion object {
        /** The error code of a hook install or remove whose preview is out of date. */
        const val HOOKS_FILE_CHANGED = "hooks_file_changed"

        /** The error code of an image upload to a server too old to take images. */
        const val IMAGES_UNAVAILABLE = "images_unavailable"

        private const val OLD_SERVER = "Your server does not take images yet. Update Rafiq on your server."

        private val SUCCESS = 200..299
        private const val UNAUTHORIZED = 401
        private const val NOT_FOUND = 404
        private const val CONFLICT = 409
        private const val UNPROCESSABLE = 422
        private const val TOO_MANY_REQUESTS = 429
        private const val MILLIS_PER_SECOND = 1_000L

        private fun <T> decode(
            body: String,
            serializer: KSerializer<T>,
        ): CommandResult<T> =
            try {
                CommandResult.Ok(protocolJson.decodeFromString(serializer, body))
            } catch (_: IllegalArgumentException) {
                // SerializationException is an IllegalArgumentException.
                CommandResult.Failed("invalid_response", "The bridge sent an answer this app cannot read.")
            }

        private fun errorOf(response: HttpResponse): ApiErrorDetail? =
            try {
                protocolJson.decodeFromString(ApiError.serializer(), response.body).error
            } catch (_: IllegalArgumentException) {
                null
            }

        /** The code of an error body, or null when the body is not one, such as Ktor's own 404 for no route. */
        private fun errorCode(response: HttpResponse): String? = errorOf(response)?.code?.takeIf { it != "not_found" }

        /** A 404 that is not the one a route means by [CommandResult.NotFound], kept apart with its code. */
        private fun otherNotFound(response: HttpResponse): CommandResult<Nothing> {
            val error = errorOf(response)
            return CommandResult.Failed(
                error?.code ?: "http_${response.status}",
                error?.message ?: "The bridge answered with HTTP ${response.status}.",
            )
        }

        private fun failure(response: HttpResponse): CommandResult<Nothing> {
            val error = errorOf(response)
            return when {
                response.status == UNAUTHORIZED -> {
                    CommandResult.Unauthorized
                }

                response.status == NOT_FOUND -> {
                    CommandResult.NotFound
                }

                response.status == TOO_MANY_REQUESTS -> {
                    CommandResult.RateLimited(response.retryAfterSeconds?.let { it * MILLIS_PER_SECOND })
                }

                response.status == CONFLICT && error?.code == "approval_gone" -> {
                    CommandResult.Gone
                }

                response.status == CONFLICT && error?.code == "turn_in_progress" -> {
                    CommandResult.Busy
                }

                else -> {
                    CommandResult.Failed(
                        error?.code ?: "http_${response.status}",
                        error?.message ?: "The bridge answered with HTTP ${response.status}.",
                    )
                }
            }
        }

        private inline fun <T, R> CommandResult<T>.map(transform: (T) -> R): CommandResult<R> =
            when (this) {
                is CommandResult.Ok -> CommandResult.Ok(transform(value))
                CommandResult.Busy -> CommandResult.Busy
                is CommandResult.RateLimited -> this
                CommandResult.Gone -> CommandResult.Gone
                CommandResult.NotFound -> CommandResult.NotFound
                CommandResult.Offline -> CommandResult.Offline
                CommandResult.Unauthorized -> CommandResult.Unauthorized
                is CommandResult.Failed -> this
            }
    }
}

/** Percent-encodes one path segment. Identifiers are opaque, so any character may need it. */
internal fun segment(value: String): String =
    buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val char = (byte.toInt() and BYTE_MASK).toChar()
            if ((char.isLetterOrDigit() && char.code < ASCII_LIMIT) || char in "-._~") {
                append(char)
            } else {
                append('%').append("%02X".format(byte.toInt() and BYTE_MASK))
            }
        }
    }

private const val BYTE_MASK = 0xFF
private const val ASCII_LIMIT = 128
