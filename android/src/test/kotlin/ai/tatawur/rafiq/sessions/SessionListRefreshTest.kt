package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pull to refresh on the session list: one at a time, always ends, and a failure is never silent. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionListRefreshTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    /** A list repository whose refresh answers when the test says. */
    private class Refreshing(
        private val inner: FakeSessionRepository = FakeSessionRepository(testScreen()),
    ) : SessionRepository by inner {
        val answers = ArrayDeque<CompletableDeferred<CommandResult<Unit>>>()
        var calls = 0
        val link get() = inner.link

        override suspend fun refresh(): CommandResult<Unit> {
            calls++
            return CompletableDeferred<CommandResult<Unit>>().also(answers::addLast).await()
        }
    }

    private fun model(repository: Refreshing) = SessionListViewModel(repository, nowMs = { 0L })

    @Test
    fun a_pull_while_one_is_on_its_way_does_nothing_and_the_indicator_ends_when_it_answers() =
        runTest(dispatcher) {
            val repository = Refreshing()
            val model = model(repository)
            backgroundScope.launch { model.state.collect {} }

            model.refresh()
            model.refresh()

            assertEquals(1, repository.calls)
            assertTrue(model.state.value.refreshing)
            repository.answers.single().complete(CommandResult.Failed("busy", "Try again."))
            assertFalse(model.state.value.refreshing)
            assertEquals(Feedback.Failed("Try again."), model.state.value.feedback)
        }

    @Test
    fun an_offline_pull_says_so_unless_the_connection_banner_already_does() =
        runTest(dispatcher) {
            val repository = Refreshing()
            val model = model(repository)
            backgroundScope.launch { model.state.collect {} }

            // A session's socket is open and still reads as live, so no banner shows.
            model.refresh()
            repository.answers.removeFirst().complete(CommandResult.Offline)
            assertEquals(Feedback.ListNotRefreshed, model.state.value.feedback)

            model.dismissFeedback()
            repository.link.value = ConnectionState.Offline(retryAtMs = null)
            model.refresh()
            repository.answers.removeFirst().complete(CommandResult.Offline)
            assertNull(model.state.value.feedback)
        }
}
