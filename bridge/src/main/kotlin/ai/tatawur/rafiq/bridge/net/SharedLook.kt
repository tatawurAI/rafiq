package ai.tatawur.rafiq.bridge.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * One result of [take], shared by every caller that asks within [maxAge] of the moment its run started. A caller
 * that asks while a run is under way waits for that run instead of starting its own, so however many sessions poll
 * at once, the system tools behind [take] run at most about once per [maxAge].
 *
 * A run is never cancelled half way by the caller that started it: others may be waiting for it, and the tools it
 * runs have their own time limits.
 *
 * @param nanos a monotonic clock in nanoseconds. Tests pass virtual time.
 */
internal class SharedLook<T>(
    private val maxAge: Duration,
    private val nanos: () -> Long = System::nanoTime,
    private val take: suspend () -> T,
) {
    private class Run<T>(
        val startedAtNanos: Long,
    ) {
        val result = CompletableDeferred<T>()
    }

    private val lock = Mutex()
    private var latest: Run<T>? = null

    /**
     * A result whose run started at most [maxAge] ago, joined while it is under way. With [fresh], always a run that
     * starts after this call, for an answer that must describe the moment of the call.
     */
    suspend fun get(fresh: Boolean = false): T {
        val (run, leads) =
            lock.withLock {
                val last = latest
                val now = nanos()
                if (!fresh && last != null && now - last.startedAtNanos <= maxAge.inWholeNanoseconds) {
                    last to false
                } else {
                    Run<T>(now).also { latest = it } to true
                }
            }
        if (leads) {
            runCatching { withContext(NonCancellable) { take() } }
                .fold(run.result::complete, run.result::completeExceptionally)
        }
        return run.result.await()
    }
}
