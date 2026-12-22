package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ThreadKind

/**
 * The thread tabs the session view shows, in tab order, and how many wait behind one "earlier" tab.
 *
 * @property earlier how many threads are left out. Zero means there is no "earlier" tab.
 */
data class ThreadTabRow(
    val shown: List<ThreadTab>,
    val earlier: Int,
)

/** A finished thread keeps its tab for this long after its last activity, in milliseconds. */
const val RECENT_THREAD_MS: Long = 10 * 60_000L

/**
 * Picks the tabs worth a place in the row, so a long session's finished subagents do not crowd it. A thread shows
 * when it is the main thread, works, waits on you, is the tab you have open, or had activity in the last
 * [RECENT_THREAD_MS]. The rest go behind one "earlier" tab, until you tap it and [showEarlier] is true.
 *
 * @param activityMs each thread's last activity, from [SessionScreenState.threadActivityMs]. A thread with none
 *   counts as not recent.
 * @param nowMs now on your server's clock, [SessionScreenState.serverNowMs], since activity times are on it too.
 * @param hidden threads that get no tab at all, not even behind "earlier", unless one is the tab you have open:
 *   the subagents of a conversation that ended, from [SessionScreenState.hiddenThreads].
 */
fun threadTabRow(
    threads: List<ThreadTab>,
    activityMs: Map<String, Long>,
    selectedId: String?,
    nowMs: Long,
    showEarlier: Boolean = false,
    hidden: Set<String> = emptySet(),
): ThreadTabRow {
    val candidates = threads.filter { it.id !in hidden || it.id == selectedId }
    if (showEarlier) return ThreadTabRow(candidates, earlier = 0)
    val shown =
        candidates.filter { thread ->
            thread.kind == ThreadKind.MAIN ||
                thread.isActive() ||
                thread.id == selectedId ||
                activityMs[thread.id]?.let { nowMs - it <= RECENT_THREAD_MS } == true
        }
    return ThreadTabRow(shown, earlier = candidates.size - shown.size)
}

/** Now on your server's clock, as the newest activity it stamped: your phone's clock may be off by any amount. */
val SessionScreenState.serverNowMs: Long
    get() = threadActivityMs.values.maxOrNull() ?: 0L

private fun ThreadTab.isActive(): Boolean =
    status == AgentState.WORKING || status == AgentState.WAITING_ON_YOU || openApprovals > 0
