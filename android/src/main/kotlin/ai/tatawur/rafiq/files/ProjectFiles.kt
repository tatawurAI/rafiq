package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.sync.BridgeApi
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.GitDiff

/**
 * Read-only access to a session's project on your server: its folders, its files and what git says changed.
 * Every path is relative to the session's project folder and uses `/`. The screens use this port, so tests
 * and previews can stand in for your server.
 */
interface ProjectFiles {
    /** One page of the entries in the folder at [path]. Pass the last page's cursor as [after] for the next. */
    suspend fun listing(
        sessionId: String,
        path: String,
        after: String? = null,
    ): CommandResult<FileListing>

    /** The file at [path] as text, at most 1 MiB of it. */
    suspend fun content(
        sessionId: String,
        path: String,
    ): CommandResult<FileContent>

    /** What changed in [scope]. With [path], the patch covers that one file. */
    suspend fun diff(
        sessionId: String,
        scope: DiffScope,
        path: String? = null,
    ): CommandResult<GitDiff>
}

/**
 * [ProjectFiles] over the bridge's `GET /files`, `GET /files/content` and `GET /git/diff`.
 *
 * @param onResult told every result, so a refused token or Tailscale login shows in the app's connection
 *   state as it does for the session repository's own calls.
 */
class BridgeProjectFiles(
    private val api: BridgeApi,
    private val onResult: (CommandResult<*>) -> Unit = {},
) : ProjectFiles {
    override suspend fun listing(
        sessionId: String,
        path: String,
        after: String?,
    ): CommandResult<FileListing> = api.files(sessionId, path, after).also(onResult)

    override suspend fun content(
        sessionId: String,
        path: String,
    ): CommandResult<FileContent> = api.fileContent(sessionId, path).also(onResult)

    override suspend fun diff(
        sessionId: String,
        scope: DiffScope,
        path: String?,
    ): CommandResult<GitDiff> = api.gitDiff(sessionId, scope, path).also(onResult)
}
