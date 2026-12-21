package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Pull to refresh and the list's "updated" time. */
@OptIn(ExperimentalCoroutinesApi::class) // The test scheduler's clock stands in for the wall clock.
class ListRefreshTest {
    private val bridge = FakeSummaries(summary("weather-app"))

    @Test
    fun refresh_fetches_the_list_at_once_and_the_list_shows_it_without_waiting_for_the_poll() =
        runTest {
            val repository = repository(this)
            val shown = mutableListOf<List<String>>()
            backgroundScope.launch { repository.sessions().collect { shown += it.titles() } }
            runCurrent()
            assertEquals(listOf("weather-app"), shown.last())
            assertEquals(1, bridge.requests)

            bridge.answer = listOf(summary("docs-site"), summary("weather-app"))
            val result = repository.refresh()
            runCurrent()

            assertEquals(CommandResult.Ok(Unit), result)
            assertEquals(2, bridge.requests, "the poll waits an hour, so only refresh asked")
            assertEquals(listOf("docs-site", "weather-app"), shown.last())
            assertEquals(testScheduler.currentTime, repository.listUpdatedAtMs.value)
            assertEquals(
                listOf(2L, 2L),
                repository.latestSummaries.value
                    ?.summaries
                    ?.map { it.lastSeq },
            )
        }

    @Test
    fun a_pull_while_the_poll_is_on_its_way_takes_the_polls_answer_and_sends_nothing_more() =
        runTest {
            val repository = repository(this)
            val slowPoll = bridge.holdNext()
            val shown = mutableListOf<List<String>>()
            backgroundScope.launch { repository.sessions().collect { shown += it.titles() } }
            runCurrent()
            val refreshing = async { repository.refresh() }
            runCurrent()
            assertEquals(1, bridge.requests, "the pull sent a second request behind the poll")

            testScheduler.advanceTimeBy(2.seconds)
            slowPoll.complete(Unit)

            assertEquals(CommandResult.Ok(Unit), refreshing.await())
            runCurrent()
            assertEquals(1, bridge.requests)
            assertEquals(listOf("weather-app"), shown.last())
            assertEquals(testScheduler.currentTime, repository.listUpdatedAtMs.value)
        }

    @Test
    fun the_updated_time_is_unset_before_the_first_answer_and_kept_when_a_refresh_fails() =
        runTest {
            val repository = repository(this)
            runCurrent()
            assertNull(repository.listUpdatedAtMs.value)

            repository.refresh()
            runCurrent()
            val answeredAtMs = repository.listUpdatedAtMs.value
            assertEquals(testScheduler.currentTime, answeredAtMs)

            bridge.down = true
            testScheduler.advanceTimeBy(30.seconds)
            val result = repository.refresh()
            runCurrent()

            assertEquals(CommandResult.Offline, result)
            assertEquals(answeredAtMs, repository.listUpdatedAtMs.value)
        }

    @Test
    fun an_answer_from_the_old_server_that_arrives_after_pairing_with_a_new_one_is_dropped() =
        runTest {
            val credentials = pairedWith()
            val store = InMemoryEventStore()
            val repository = repository(this, credentials, store)
            val answer = bridge.holdNext()
            val refreshing = async { repository.refresh() }
            runCurrent()

            credentials.value = BridgeCredentials("https://other.example.ts.net", "other-token")
            runCurrent()
            answer.complete(Unit)
            refreshing.await()
            runCurrent()

            assertEquals(emptyList(), store.summaries(), "the old server's list was cached for the new one")
            assertNull(repository.latestSummaries.value)
            assertNull(repository.listUpdatedAtMs.value)
        }

    @Test
    fun pairing_away_and_back_does_not_bring_back_the_list_from_before() =
        runTest {
            val credentials = pairedWith()
            val repository = repository(this, credentials)
            repository.refresh()
            runCurrent()

            credentials.value = BridgeCredentials("https://other.example.ts.net", "other-token")
            runCurrent()
            credentials.value = pairedWith().value
            runCurrent()

            assertNull(repository.latestSummaries.value)
            assertNull(repository.listUpdatedAtMs.value)
        }

    @Test
    fun a_new_token_for_the_same_server_keeps_the_list() =
        runTest {
            val credentials = pairedWith()
            val repository = repository(this, credentials)
            repository.refresh()
            runCurrent()

            credentials.value = BridgeCredentials(checkNotNull(credentials.value).baseUrl, "rotated-token")
            runCurrent()

            assertEquals(listOf("ses_weather-app"), repository.latestSummaries.value?.ids())
        }

    @Test
    fun the_new_servers_first_answer_is_kept_even_when_it_lands_before_the_old_list_is_dropped() =
        runTest {
            val credentials = pairedWith()
            val repository = repository(this, credentials)
            repository.refresh()
            runCurrent()

            // Nothing in between lets the repository's own coroutines run, so the answer lands first.
            credentials.value = BridgeCredentials("https://other.example.ts.net", "other-token")
            bridge.answer = listOf(summary("docs-site"))
            repository.refresh()
            runCurrent()

            assertEquals(listOf("ses_docs-site"), repository.latestSummaries.value?.ids())
        }

    private fun repository(
        scope: TestScope,
        credentials: MutableStateFlow<BridgeCredentials?> = pairedWith(),
        store: EventStore = InMemoryEventStore(),
    ) = SyncingSessionRepository(
        http = bridge,
        source = { _, _ -> flow { throw IOException("No sockets in this test.") } },
        store = store,
        conditions = FakeConditions(),
        credentials = credentials,
        scope = scope.backgroundScope,
        nowMs = { scope.testScheduler.currentTime },
        random = Random(seed = 1),
        pollInterval = 1.hours,
    )

    private fun List<SessionListItem>.titles() = map { it.session.title }

    private fun PolledSummaries.ids() = summaries.map { it.session.id }

    private fun summary(name: String) =
        SessionSummary(
            // Newer names sort first: "docs-site" is updated after "weather-app".
            Session("ses_$name", "claude-code", "/srv/$name", name, AgentState.DONE, 0, 100L - name.length),
            lastSeq = 2,
        )
}

/**
 * `GET /sessions/summaries` answering [answer] as it was when the request arrived, or no connection while [down].
 * A request taken by [holdNext] answers only once its gate completes.
 */
private class FakeSummaries(
    vararg initial: SessionSummary,
) : HttpTransport {
    var answer = initial.toList()
    var down = false
    var requests = 0
    private val gates = ArrayDeque<CompletableDeferred<Unit>>()

    fun holdNext(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also(gates::addLast)

    override suspend fun execute(request: HttpRequest): HttpResponse {
        check(request.url.endsWith("/sessions/summaries")) { "Unexpected request $request" }
        requests++
        val body = protocolJson.encodeToString(ListSerializer(SessionSummary.serializer()), answer)
        gates.removeFirstOrNull()?.await()
        if (down) throw IOException("Network is unreachable")
        return HttpResponse(200, body)
    }
}
