package ai.tatawur.rafiq.bridge.uploads

import ai.tatawur.rafiq.bridge.agent.AgentSession
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes

/**
 * The uploads [ids] names for a prompt to [sessionId], read and checked before anything is logged or typed. None
 * named gives none. On a server that keeps no uploads every id is unknown.
 *
 * @throws SessionException.NotFound with [ImageErrorCodes.UNKNOWN_IMAGE] as [ImageUploads.resolve] says.
 */
internal suspend fun ImageUploads?.forPrompt(
    sessionId: String,
    ids: List<String>,
): List<ResolvedImage> =
    when {
        ids.isEmpty() -> emptyList()
        this == null -> throw SessionException.NotFound(ImageErrorCodes.UNKNOWN_IMAGE, "This server takes no images.")
        else -> resolve(sessionId, ids)
    }

/**
 * This session, when it can take [attached].
 *
 * @throws SessionException.Conflict with [ImageErrorCodes.IMAGES_NOT_SUPPORTED] when there are images and the agent
 *   said it takes none.
 */
internal fun AgentSession.takingImages(attached: List<ResolvedImage>): AgentSession {
    if (attached.isNotEmpty() && !acceptsImages) {
        throw SessionException.Conflict(
            ImageErrorCodes.IMAGES_NOT_SUPPORTED,
            "This session's agent does not take images.",
        )
    }
    return this
}
