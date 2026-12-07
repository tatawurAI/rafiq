package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.api.AuthErrorCodes
import ai.tatawur.rafiq.protocol.api.FileErrorCodes

/**
 * Why the phone cannot show a folder, a file or the changes. The screen turns each into a plain sentence and
 * never shows the bridge's error code.
 *
 * @property retryable true when trying the same request again could work, so the screen offers "Try again".
 */
enum class FileProblem(
    val retryable: Boolean,
) {
    OFFLINE(retryable = true),
    UNAUTHORIZED(retryable = false),
    IDENTITY_REFUSED(retryable = true),
    RATE_LIMITED(retryable = true),

    /** A 404. The client drops its code, so it covers a file that is gone and a session that ended. */
    NOT_FOUND(retryable = true),
    NO_PROJECT_FOLDER(retryable = false),
    INVALID_PATH(retryable = false),
    OUTSIDE_PROJECT(retryable = false),
    GIT_INTERNALS(retryable = false),
    WITHHELD(retryable = false),
    NOT_A_FOLDER(retryable = false),
    NOT_A_FILE(retryable = false),
    NOT_A_REPO(retryable = false),
    GIT_FAILED(retryable = true),
    READ_TIMED_OUT(retryable = true),

    /** The app and your server disagree on the request: `missing_session`, `invalid_scope`, an unreadable answer. */
    OUT_OF_STEP(retryable = false),

    /** Anything else your server answered. */
    UNEXPECTED(retryable = true),
}

/** The problem this failed result stands for. An [CommandResult.Ok] has none and maps to [FileProblem.UNEXPECTED]. */
fun CommandResult<*>.fileProblem(): FileProblem =
    when (this) {
        is CommandResult.Ok -> FileProblem.UNEXPECTED
        CommandResult.Offline -> FileProblem.OFFLINE
        CommandResult.Unauthorized -> FileProblem.UNAUTHORIZED
        is CommandResult.RateLimited -> FileProblem.RATE_LIMITED
        CommandResult.NotFound -> FileProblem.NOT_FOUND
        CommandResult.Busy, CommandResult.Gone -> FileProblem.UNEXPECTED
        is CommandResult.Failed -> problemForCode(code)
    }

private fun problemForCode(code: String): FileProblem =
    when (code) {
        FileErrorCodes.SESSION_NOT_FOUND, FileErrorCodes.FILE_NOT_FOUND -> FileProblem.NOT_FOUND
        FileErrorCodes.NO_PROJECT -> FileProblem.NO_PROJECT_FOLDER
        FileErrorCodes.INVALID_PATH -> FileProblem.INVALID_PATH
        FileErrorCodes.OUTSIDE_PROJECT -> FileProblem.OUTSIDE_PROJECT
        FileErrorCodes.GIT_INTERNALS -> FileProblem.GIT_INTERNALS
        FileErrorCodes.WITHHELD -> FileProblem.WITHHELD
        FileErrorCodes.NOT_A_FOLDER -> FileProblem.NOT_A_FOLDER
        FileErrorCodes.NOT_A_FILE -> FileProblem.NOT_A_FILE
        FileErrorCodes.NOT_A_REPO -> FileProblem.NOT_A_REPO
        FileErrorCodes.GIT_FAILED -> FileProblem.GIT_FAILED
        FileErrorCodes.READ_TIMED_OUT -> FileProblem.READ_TIMED_OUT
        FileErrorCodes.MISSING_SESSION, FileErrorCodes.INVALID_SCOPE, INVALID_RESPONSE -> FileProblem.OUT_OF_STEP
        AuthErrorCodes.IDENTITY_MISMATCH -> FileProblem.IDENTITY_REFUSED
        else -> FileProblem.UNEXPECTED
    }

// BridgeApi's code for an answer it could not decode.
private const val INVALID_RESPONSE = "invalid_response"
