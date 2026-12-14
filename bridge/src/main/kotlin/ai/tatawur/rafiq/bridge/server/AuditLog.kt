package ai.tatawur.rafiq.bridge.server

/**
 * The audit log for what a phone does through Chat (ADR 0013 guard 11, issue #53), for each read of
 * Terminal scrollback, for each way into a live preview (ADR 0015), and for each image a phone uploads. Terminal opens
 * and closes are already logged by the terminal route. Text is never written, only its SHA-256 as lowercase hex, and
 * keystrokes and image contents are never logged at all.
 */
interface AuditLog {
    /** A prompt sent from Chat. */
    fun chatPrompt(
        deviceId: String,
        sessionId: String,
        textSha256: String,
    )

    /** Hooks installed in [projectPath] from a phone. [fileSha256] is the SHA-256 of the settings file written. */
    fun hooksInstalled(
        deviceId: String,
        projectPath: String,
        fileSha256: String,
    )

    /** Hooks removed from [projectPath]. [fileSha256] is the file left behind, or null when it was deleted. */
    fun hooksRemoved(
        deviceId: String,
        projectPath: String,
        fileSha256: String?,
    )

    /** A prompt from Chat that the bridge refused, with the refusal's [code], for example `input_not_empty`. */
    fun chatPromptRefused(
        deviceId: String,
        sessionId: String,
        code: String,
        textSha256: String,
    )

    /** An approval answered from a phone. [optionId] is the option chosen. */
    fun approvalAnswer(
        deviceId: String,
        sessionId: String,
        approvalId: String,
        optionId: String,
    )

    /**
     * A read of Terminal scrollback (`GET /terminal/history`). [window] is the window index asked for, or null
     * for the session's current window. [lines] is the number of history lines asked for, after the cap.
     */
    fun terminalHistory(
        deviceId: String,
        sessionId: String,
        window: Int?,
        lines: Int,
    )

    /**
     * A call to `POST /auth/{id}/callback` (ADR 0015). [outcome] is `delivered:<status>` or the error code. The
     * session, provider and port are null when the call did not get as far as a flow. The URL and its query are
     * never passed here.
     */
    fun authCallback(
        deviceId: String,
        sessionId: String?,
        authId: String,
        provider: String?,
        port: Int?,
        outcome: String,
    )

    /**
     * A call to `POST /sessions/{id}/sign-in` (ADR 0017): a sign-in link tapped in the session. [outcome] is
     * `started`, the refusal as `sign_in_refused:<reason>`, or another error code. [authId] is the flow it opened, or
     * null when none did. The URL is never passed here.
     */
    fun signInStart(
        deviceId: String,
        sessionId: String,
        authId: String?,
        outcome: String,
    )

    /**
     * A step into a live preview: the open route asked for a ticket, or the preview's proxy swapped a ticket for a
     * cookie. [outcome] is `opened`, `entered` or the refusal's error code. Never a ticket, a cookie or a URL.
     * [sessionId] and [port] are null when the preview is unknown.
     */
    fun preview(
        deviceId: String,
        sessionId: String?,
        previewId: String,
        port: Int?,
        outcome: String,
    )

    /**
     * An image upload to `POST /sessions/{id}/images`. [outcome] is `stored` or the refusal's error code. [sizeBytes]
     * is how much the phone sent, or -1 for a body too large to read that did not say. [mimeType] is the type read
     * from the bytes, or null when none was. Never the image.
     */
    fun imageUpload(
        deviceId: String,
        sessionId: String,
        sizeBytes: Long,
        mimeType: String?,
        outcome: String,
    )
}
