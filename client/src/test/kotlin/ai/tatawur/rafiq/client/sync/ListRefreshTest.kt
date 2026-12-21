package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.SessionSummary
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            testScheduler.advanceTimeBy(7.seconds)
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
    fun a_new_pairing_does_not_show_the_old_servers_list_or_time() =
        runTest {
            val credentials = pairedWith()
            val repository = repository(this, credentials)
            repository.refresh()
            runCurrent()

            credentials.value = BridgeCredentials("https://other.example.ts.net", "other-token")
            runCurrent()

            assertNull(repository.listUpdatedAtMs.value)
            assertNull(repository.latestSummaries.value)
        }

    private fun repository(
        scope: TestScope,
        credentials: MutableStateFlow<BridgeCredentials?> = pairedWith(),
    ) = SyncingSessionRepository(
        http = bridge,
        source = { _, _ -> flow { throw IOException("No sockets in this test.") } },
        store = InMemoryEventStore(),
        conditions = FakeConditions(),
        credentials = credentials,
        scope = scope.backgroundScope,
        nowMs = { scope.testScheduler.currentTime },
        random = Random(seed = 1),
        pollInterval = 1.hours,
    )

    private fun List<SessionListItem>.titles() = map { it.session.title }

    private fun summary(name: String) =
        SessionSummary(
            // Newer names sort first: "docs-site" is updated after "weather-app".
            Session("ses_$name", "claude-code", "/srv/$name", name, AgentState.DONE, 0, 100L - name.length),
            lastSeq = 2,
        )
}

/** `GET /sessions/summaries` answering [answer], or no connection while [down]. */
private class FakeSummaries(
    vararg initial: SessionSummary,
) : HttpTransport {
    var answer = initial.toList()
    var down = false
    var requests = 0

    override suspend fun execute(request: HttpRequest): HttpResponse {
        check(request.url.endsWith("/sessions/summaries")) { "Unexpected request $request" }
        requests++
        if (down) throw IOException("Network is unreachable")
        return HttpResponse(200, protocolJson.encodeToString(ListSerializer(SessionSummary.serializer()), answer))
    }
}
