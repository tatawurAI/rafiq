package ai.tatawur.rafiq.bridge.preview

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Ends previews nobody uses (ADR 0017, "Previews open on demand"). Closing the preview browser on your phone does
 * not end a preview. Without this, a preview left open in a pocket would hold its slot until its port went away.
 * A preview whose last request through the proxy is [idleAfter] old or more ends, and its slot frees. It is looked
 * at every [every], so a preview ends at most that much after it went idle.
 *
 * @param open the previews open now.
 * @param lastUsedAt when a preview last had a request, or opened, in [now]'s milliseconds. Null when unknown, which
 *   leaves the preview alone.
 * @param end ends a preview, with `preview_ended`, and frees its slot.
 * @param now the clock, in milliseconds.
 */
class PreviewIdleEnd(
    private val open: () -> List<Preview>,
    private val lastUsedAt: (previewId: String) -> Long?,
    private val end: suspend (previewId: String) -> Unit,
    private val now: () -> Long,
    private val idleAfter: Duration = IDLE_AFTER,
    private val every: Duration = CHECK_EVERY,
) {
    /** Looks at the open previews every [every] in [scope] until it is cancelled. */
    fun start(scope: CoroutineScope): Job =
        scope.launch {
            while (true) {
                delay(every)
                endIdle()
            }
        }

    /** Ends every open preview that has been idle for [idleAfter] or more. */
    suspend fun endIdle() {
        val at = now()
        open()
            .filter { preview -> lastUsedAt(preview.id)?.let { at - it >= idleAfter.inWholeMilliseconds } == true }
            .forEach { end(it.id) }
    }

    companion object {
        /** How long a preview may go without a request before it ends. */
        val IDLE_AFTER: Duration = 15.minutes

        /** How often open previews are looked at. */
        val CHECK_EVERY: Duration = 30.seconds
    }
}
