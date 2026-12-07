package ai.tatawur.rafiq.bridge.files

import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs blocking file reads on a few threads of their own, each with a time limit. Opening a pipe blocks until
 * something writes to it, and no interrupt ends that, so a pipe swapped in for a file after the checks could hold a
 * thread for good. Here it holds one of at most [threads], and the request gets an answer after [timeout].
 */
internal class BoundedReader(
    threads: Int = 4,
    private val timeout: Duration = 5.seconds,
) {
    private val pool =
        ThreadPoolExecutor(0, threads, IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "file-read").apply { isDaemon = true }
        }

    /** What [block] returned, or null when it took longer than the timeout or every thread is busy. */
    fun <T : Any> read(block: () -> T?): Outcome<T> {
        val future =
            try {
                pool.submit<T?>(block)
            } catch (_: RejectedExecutionException) {
                return Outcome.Busy
            }
        return try {
            Outcome.Done(future.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS))
        } catch (_: TimeoutException) {
            future.cancel(true)
            Outcome.Busy
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    /** How a read ended. */
    sealed interface Outcome<out T> {
        /** It finished with [value], which is null when the read itself declined. */
        data class Done<T>(
            val value: T?,
        ) : Outcome<T>

        /** It ran out of time, or no thread was free. */
        data object Busy : Outcome<Nothing>
    }

    private companion object {
        const val IDLE_SECONDS = 30L
    }
}
