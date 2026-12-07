package ai.tatawur.rafiq.bridge.files

import org.slf4j.LoggerFactory
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs blocking file reads on a few threads of their own, each with a time limit. Opening a pipe blocks until
 * something writes to it, and no interrupt ends that, so a pipe swapped in for a file after the checks could hold a
 * thread for good. Here it holds one of at most [threads], and the request gets an answer after [timeout]. When
 * every thread is taken, a new read is refused at once rather than queued behind stuck ones, and [warn] is told,
 * at most once a minute by [nowMs].
 */
internal class BoundedReader(
    threads: Int = 8,
    private val timeout: Duration = 5.seconds,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val warn: (String) -> Unit = { LoggerFactory.getLogger(BoundedReader::class.java).warn(it) },
) {
    private val lastWarningMs = AtomicLong(Long.MIN_VALUE)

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
                warnBusy()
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

    private fun warnBusy() {
        val now = nowMs()
        val last = lastWarningMs.get()
        if ((last == Long.MIN_VALUE || now - last >= WARNING_INTERVAL_MS) && lastWarningMs.compareAndSet(last, now)) {
            warn("Every file read thread is busy, so file reads are refused. A read may be stuck on a pipe.")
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
        const val WARNING_INTERVAL_MS = 60_000L
    }
}
