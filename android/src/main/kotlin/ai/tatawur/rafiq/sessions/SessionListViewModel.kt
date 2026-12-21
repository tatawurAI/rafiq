package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Everything the session list shows.
 *
 * @property isLoaded false until the repository's first list arrives, so an empty cache is not
 *   mistaken for "no sessions".
 * @property items the rows under the current [filter], newest update first.
 * @property counts how many rows each filter chip would show.
 * @property oldestWaiting the session that has waited on you longest, whatever the filter. The
 *   half-folded layout shows it below the hinge with full-size buttons.
 * @property answering approval ids whose answer is on its way. Their buttons are disabled until the
 *   repository drops the approval, or until an answer fails in a way that can be tried again.
 * @property refreshing a pull to refresh is waiting for your server's answer.
 * @property updated how long ago the list came from your server, or null before it first has.
 */
data class SessionListUiState(
    val isLoaded: Boolean = false,
    val items: List<SessionListItem> = emptyList(),
    val filter: SessionFilter = SessionFilter.ALL,
    val counts: Map<SessionFilter, Int> = emptyMap(),
    val connection: ConnectionState = ConnectionState.Connecting,
    val answering: Set<String> = emptySet(),
    val feedback: Feedback? = null,
    val oldestWaiting: SessionListItem? = null,
    val refreshing: Boolean = false,
    val updated: ListUpdated? = null,
)

/**
 * State holder for the session list. It reads only from [repository].
 *
 * @param nowMs the wall clock in milliseconds since the Unix epoch, read once a second for
 *   [SessionListUiState.updated].
 */
@OptIn(ExperimentalCoroutinesApi::class) // flatMapLatest restarts the clock when a new list arrives.
class SessionListViewModel(
    private val repository: SessionRepository,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val filter = MutableStateFlow(SessionFilter.ALL)
    private val answering = MutableStateFlow<Set<String>>(emptySet())
    private val feedback = MutableStateFlow<Feedback?>(null)
    private val refreshing = MutableStateFlow(false)

    // Ticks only while the list is on screen, as part of [state].
    private val updated: Flow<ListUpdated?> =
        repository.listUpdatedAtMs
            .flatMapLatest { atMs ->
                if (atMs == null) {
                    flowOf<ListUpdated?>(null)
                } else {
                    flow<ListUpdated?> {
                        while (true) {
                            emit(ListUpdated.of(atMs, nowMs()))
                            delay(TICK_MS)
                        }
                    }
                }
            }.distinctUntilChanged()

    private val progress: Flow<Pair<Boolean, ListUpdated?>> = combine(refreshing, updated, ::Pair)

    val state: StateFlow<SessionListUiState> =
        combine(
            repository.sessions(),
            combine(filter, answering, feedback, ::Triple),
            repository.connection,
            progress,
        ) { all, (filter, answering, feedback), connection, (refreshing, updated) ->
            val openIds = all.flatMapTo(mutableSetOf()) { item -> item.openApprovals.map { it.id } }
            SessionListUiState(
                isLoaded = true,
                items = all.filter(filter::matches),
                filter = filter,
                counts = all.countsByFilter(),
                connection = connection,
                answering = answering intersect openIds,
                feedback = feedback,
                oldestWaiting = all.oldestWaiting(),
                refreshing = refreshing,
                updated = updated,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), SessionListUiState())

    fun selectFilter(value: SessionFilter) {
        filter.value = value
    }

    /**
     * Answers an approval from its row. A second tap while the first answer is on its way does
     * nothing. After a successful answer the buttons stay disabled until `approval_resolved` makes the
     * repository drop the approval.
     */
    fun approve(
        approvalId: String,
        optionId: String,
    ) {
        if (approvalId in answering.value) return
        answering.update { it + approvalId }
        viewModelScope.launch {
            val result = repository.approve(approvalId, optionId)
            if (result.canRetryAnswer()) answering.update { it - approvalId }
            feedback.value = result.feedback()
        }
    }

    /**
     * Pull to refresh: asks your server for the list now and holds [SessionListUiState.refreshing] until it
     * answers. A pull while one is on its way does nothing. A failed pull always says so: offline is left to
     * the connection banner when it shows, and said as feedback when it does not.
     */
    fun refresh() {
        if (!refreshing.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                refreshFeedback(repository.refresh())?.let { feedback.value = it }
            } finally {
                refreshing.value = false
            }
        }
    }

    private fun refreshFeedback(result: CommandResult<Unit>): Feedback? =
        when {
            result != CommandResult.Offline -> result.feedback()
            repository.connection.value is ConnectionState.Offline -> null
            else -> Feedback.ListNotRefreshed
        }

    fun dismissFeedback() {
        feedback.value = null
    }

    private companion object {
        // Keeps the upstream flow alive across a configuration change such as unfolding.
        const val STOP_TIMEOUT_MS = 5_000L
        const val TICK_MS = 1_000L
    }
}
