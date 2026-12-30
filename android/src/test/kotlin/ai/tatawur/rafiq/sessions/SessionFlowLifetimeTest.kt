package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionLoad
import ai.tatawur.rafiq.client.sync.BacklogBridge
import ai.tatawur.rafiq.client.sync.EventSource
import ai.tatawur.rafiq.client.sync.FakeConditions
import ai.tatawur.rafiq.client.sync.InMemoryEventStore
import ai.tatawur.rafiq.client.sync.SocketFrame
import ai.tatawur.rafiq.client.sync.SyncingSessionRepository
import ai.tatawur.rafiq.client.sync.pairedWith
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How long a session's view keeps the session's flow, through the screen's state holder and the real repository: for
 * the view model's life, without a socket while the app is in the background, and not a moment longer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionFlowLifetimeTest {
    private val main = StandardTestDispatcher()
    private val log = LongChat.events(events = 40)

    @BeforeEach
    fun setUp() = Dispatchers.setMain(main)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun the_background_closes_the_socket_and_the_return_catches_up_in_one_request_with_the_chat_on_screen() =
        runTest(main) {
            val app = App(this, cached())
            val viewModel = app.viewModel()
            val screen = backgroundScope.launch { viewModel.state.collect {} }
            runCurrent()
            assertTrue(viewModel.state.value.isLoaded)

            // You leave the app for a minute: the screen stops collecting, and the app is in the background.
            screen.cancel()
            app.conditions.visible.value = false
            advanceTimeBy(60_000)
            assertEquals(0, app.source.live, "no socket in the background")

            app.conditions.visible.value = true
            val shown = mutableListOf<Boolean>()
            backgroundScope.launch { viewModel.state.collect { shown += it.isLoaded } }
            runCurrent()

            assertTrue(shown.all { it }, "never back to loading: $shown")
            assertEquals(2, app.bridge.requestedAfter.size, "one request on return")
            assertEquals(1, app.source.live)
        }

    @Test
    fun a_view_model_that_is_cleared_leaves_no_socket_or_state_behind() =
        runTest(main) {
            val app = App(this, cached())
            val store = ViewModelStore()
            val viewModel = app.viewModel(store)
            backgroundScope.launch { viewModel.state.collect {} }
            runCurrent()
            assertEquals(1, app.source.live)

            store.clear()
            advanceTimeBy(10_000)

            assertEquals(0, app.source.live)
            val next = app.repository.openSession(LongChat.SESSION_ID).first()
            assertIs<SessionLoad.Loading>(next, "a later open starts afresh, with nothing replayed")
        }

    private suspend fun cached() = InMemoryEventStore().apply { appendAll(log) }

    /** The real repository over [store], whose chat your server confirms, with a socket that counts itself. */
    private inner class App(
        test: TestScope,
        store: InMemoryEventStore,
    ) {
        private val work = StandardTestDispatcher(test.testScheduler)
        val bridge = BacklogBridge(log, LongChat.SESSION_ID)
        val source = CountingSource()
        val conditions = FakeConditions()
        val repository =
            SyncingSessionRepository(
                http = bridge,
                source = source,
                store = store,
                conditions = conditions,
                credentials = pairedWith(),
                scope = test.backgroundScope,
                work = work,
                nowMs = { test.testScheduler.currentTime },
                random = Random(seed = 1),
            )

        fun viewModel(store: ViewModelStore = ViewModelStore()): SessionViewModel =
            ViewModelProvider.create(
                store,
                viewModelFactory {
                    initializer { SessionViewModel(repository, LongChat.SESSION_ID, listDispatcher = work) }
                },
            )[SessionViewModel::class]
    }

    /** A socket that opens and stays quiet, counting the sockets still open. */
    private class CountingSource : EventSource {
        var live = 0

        override fun open(
            url: String,
            token: String,
        ) = flow {
            live++
            try {
                emit(SocketFrame.Opened)
                awaitCancellation()
            } finally {
                live--
            }
        }
    }
}
