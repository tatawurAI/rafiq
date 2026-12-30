package ai.tatawur.rafiq.client.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlin.time.Duration

/**
 * One running flow per key, shared by everyone who collects that key. The first collector starts it, and every later
 * one gets its latest value at once and then what follows. When the last collector leaves, it keeps running for
 * [stopAfter], so a collector that comes straight back finds it as it was; after that it stops and is forgotten,
 * latest value included. When the flow fails, every collector then collecting it fails with that error, and the flow
 * is forgotten at once, so the next collector starts it again.
 *
 * Each collector gets the values conflated: one that is busy skips to the newest value instead of holding up the
 * shared flow, and with it every other collector. So the values must be snapshots, each standing on its own.
 *
 * @param scope where the shared flows run. Cancelling it stops them all.
 */
internal class SharedByKey<K : Any, T>(
    private val scope: CoroutineScope,
    private val stopAfter: Duration,
) {
    private val lock = Any()
    private val entries = HashMap<K, Entry<T>>()

    private class Entry<T>(
        val job: Job,
    ) {
        lateinit var shared: SharedFlow<Result<T>>
        var collectors = 0
        var stop: Job? = null
    }

    /** The keys of the flows that run now, for tests that nothing is left behind. */
    val keys: Set<K> get() = synchronized(lock) { entries.keys.toSet() }

    /**
     * The shared flow of [key], started from [open] if none runs. It never completes, but it can fail. While
     * [isCurrent] says no, as for a key of a pairing that just ended, nothing starts and the collector waits, to be
     * cancelled by whoever moves it to a current key.
     */
    fun flow(
        key: K,
        isCurrent: (K) -> Boolean = { true },
        open: () -> Flow<T>,
    ): Flow<T> =
        flow {
            val entry = acquire(key, isCurrent, open) ?: awaitCancellation()
            try {
                entry.shared.conflate().collect { emit(it.getOrThrow()) }
            } finally {
                release(key, entry)
            }
        }

    /** Stops and forgets every flow whose key matches [stale], at once, as when the pairing it was opened for ends. */
    fun retire(stale: (K) -> Boolean) {
        val gone =
            synchronized(lock) {
                entries.keys.filter(stale).mapNotNull(entries::remove)
            }
        gone.forEach { it.job.cancel() }
    }

    private fun acquire(
        key: K,
        isCurrent: (K) -> Boolean,
        open: () -> Flow<T>,
    ): Entry<T>? =
        synchronized(lock) {
            // Checked before the lookup too: a collector that read the key just before it went stale must not join
            // the flow still running for it, whose last value belongs to what ended.
            if (!isCurrent(key)) return@synchronized null
            val entry = entries[key] ?: start(key, open)
            entry.apply {
                collectors++
                stop?.cancel()
                stop = null
            }
        }

    // Called holding the lock. The entry is in the map before its flow starts, so a flow that fails at once, on a
    // dispatcher that runs it right here, finds it there to forget.
    private fun start(
        key: K,
        open: () -> Flow<T>,
    ): Entry<T> {
        val entry = Entry<T>(SupervisorJob(scope.coroutineContext[Job]))
        entries[key] = entry
        entry.shared =
            open()
                .map { Result.success(it) }
                .catch { failed ->
                    emit(Result.failure(failed))
                    forget(key, entry)
                }.shareIn(scope + entry.job, SharingStarted.Eagerly, replay = 1)
        return entry
    }

    private fun release(
        key: K,
        entry: Entry<T>,
    ) {
        synchronized(lock) {
            entry.collectors--
            if (entry.collectors > 0 || entries[key] !== entry) return
            entry.stop =
                scope.launch {
                    delay(stopAfter)
                    synchronized(lock) {
                        if (entry.collectors == 0 && entries[key] === entry) entries.remove(key) else null
                    }?.job?.cancel()
                }
        }
    }

    private fun forget(
        key: K,
        entry: Entry<T>,
    ) {
        synchronized(lock) { if (entries[key] === entry) entries.remove(key) }
        entry.job.cancel()
    }
}
