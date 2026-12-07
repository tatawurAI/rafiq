package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.files.GitDiffer
import ai.tatawur.rafiq.bridge.files.ProjectFileBrowser
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.bridge.sessions.SessionManager
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/**
 * `GET /files`, `GET /files/content` and `GET /git/diff`, read-only views of a session's project folder (issue #22).
 * Each names the session with `?session=`, so the folder comes from the session and never from the request, and
 * takes paths relative to that folder. Only sessions you can see are reachable. Like every route but `/health`,
 * they need the device token. The work is in [ProjectFileBrowser] and [GitDiffer].
 */
internal fun Route.fileRoutes(
    sessions: SessionManager,
    browser: ProjectFileBrowser,
    differ: GitDiffer,
) {
    suspend fun projectOf(call: ApplicationCall): String {
        val id =
            call.request.queryParameters["session"]
                ?: throw SessionException.Invalid(FileErrorCodes.MISSING_SESSION, "Add ?session= with a session id.")
        return sessions.sessions().firstOrNull { it.id == id }?.projectPath
            ?: throw SessionException.NotFound(FileErrorCodes.SESSION_NOT_FOUND, "No session '$id'.")
    }
    get("/files") {
        val query = call.request.queryParameters
        call.respond(browser.list(projectOf(call), query["path"].orEmpty(), query["after"]))
    }
    get("/files/content") {
        val path =
            call.request.queryParameters["path"]?.takeIf { it.isNotEmpty() }
                ?: throw SessionException.Invalid(FileErrorCodes.INVALID_PATH, "Add ?path= with a file's path.")
        call.respond(browser.read(projectOf(call), path))
    }
    get("/git/diff") {
        val query = call.request.queryParameters
        val scope =
            query["scope"]?.let { wire ->
                DiffScope.entries.firstOrNull { it.wireName == wire && it != DiffScope.UNKNOWN }
                    ?: throw SessionException.Invalid(
                        FileErrorCodes.INVALID_SCOPE,
                        "scope must be head, staged or unstaged.",
                    )
            } ?: DiffScope.HEAD
        call.respond(differ.diff(projectOf(call), scope, query["path"]?.takeIf { it.isNotEmpty() }))
    }
}
