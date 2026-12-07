package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.api.AuthErrorCodes
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import androidx.annotation.StringRes

/**
 * Why the phone cannot show a folder, a file or the changes. The screen turns each into a plain sentence and
 * never shows the bridge's error code.
 *
 * @property retryable true when trying the same request again could work, so the screen offers "Try again".
 * @property message the sentence the screen shows.
 */
enum class FileProblem(
    val retryable: Boolean,
    @StringRes val message: Int,
) {
    OFFLINE(true, R.string.files_problem_offline),
    UNAUTHORIZED(false, R.string.files_problem_unauthorized),
    IDENTITY_REFUSED(true, R.string.files_problem_identity),
    RATE_LIMITED(true, R.string.files_problem_rate_limited),

    /** A 404. The client drops its code, so it covers a file that is gone and a session that ended. */
    NOT_FOUND(true, R.string.files_problem_not_found),
    NO_PROJECT_FOLDER(false, R.string.files_problem_no_project),
    INVALID_PATH(false, R.string.files_problem_invalid_path),
    OUTSIDE_PROJECT(false, R.string.files_problem_outside_project),
    GIT_INTERNALS(false, R.string.files_problem_git_internals),
    WITHHELD(false, R.string.files_problem_withheld),
    NOT_A_FOLDER(false, R.string.files_problem_not_a_folder),
    NOT_A_FILE(false, R.string.files_problem_not_a_file),
    NOT_A_REPO(false, R.string.files_problem_not_a_repo),
    GIT_FAILED(true, R.string.files_problem_git_failed),
    READ_TIMED_OUT(true, R.string.files_problem_read_timed_out),

    /** The app and your server disagree on the request: `missing_session`, `invalid_scope`, an unreadable answer. */
    OUT_OF_STEP(false, R.string.files_problem_out_of_step),

    /** Anything else your server answered. */
    UNEXPECTED(true, R.string.files_problem_unexpected),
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

private fun problemForCode(code: String): FileProblem = PROBLEMS_BY_CODE[code] ?: FileProblem.UNEXPECTED

private val PROBLEMS_BY_CODE =
    mapOf(
        FileErrorCodes.SESSION_NOT_FOUND to FileProblem.NOT_FOUND,
        FileErrorCodes.FILE_NOT_FOUND to FileProblem.NOT_FOUND,
        FileErrorCodes.NO_PROJECT to FileProblem.NO_PROJECT_FOLDER,
        FileErrorCodes.INVALID_PATH to FileProblem.INVALID_PATH,
        FileErrorCodes.OUTSIDE_PROJECT to FileProblem.OUTSIDE_PROJECT,
        FileErrorCodes.GIT_INTERNALS to FileProblem.GIT_INTERNALS,
        FileErrorCodes.WITHHELD to FileProblem.WITHHELD,
        FileErrorCodes.NOT_A_FOLDER to FileProblem.NOT_A_FOLDER,
        FileErrorCodes.NOT_A_FILE to FileProblem.NOT_A_FILE,
        FileErrorCodes.NOT_A_REPO to FileProblem.NOT_A_REPO,
        FileErrorCodes.GIT_FAILED to FileProblem.GIT_FAILED,
        FileErrorCodes.READ_TIMED_OUT to FileProblem.READ_TIMED_OUT,
        FileErrorCodes.MISSING_SESSION to FileProblem.OUT_OF_STEP,
        FileErrorCodes.INVALID_SCOPE to FileProblem.OUT_OF_STEP,
        // BridgeApi's code for an answer it could not decode.
        "invalid_response" to FileProblem.OUT_OF_STEP,
        AuthErrorCodes.IDENTITY_MISMATCH to FileProblem.IDENTITY_REFUSED,
    )
