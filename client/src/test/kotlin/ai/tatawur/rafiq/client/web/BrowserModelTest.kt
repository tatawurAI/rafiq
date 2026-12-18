package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionReducer
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.AuthKind
import ai.tatawur.rafiq.protocol.AuthOutcome
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The sign-in and preview browsers' state holders: the callback goes to your server once and never into state,
 * the browsers open only what the policies allow, and a preview opens only through its ticket.
 */
class BrowserModelTest {
    private val bridge = WebOrigin("https", "rafiq-server.example.ts.net", 443)
    private val signInUrl = "https://login.example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A49152%2Fcb"
    private val callback = "http://localhost:49152/cb?code=placeholder-code&state=s1"
    private val redirect =
        EventPayload.AuthRequired("au_1", "Example", AuthKind.REDIRECT, signInUrl, callbackPort = 49152)
    private val preview =
        EventPayload.PreviewAvailable(
            "pv_1",
            "https://rafiq-server.example.ts.net:8443/",
            "vite on port 5173",
            5173,
        )

    @Test
    fun the_callback_is_posted_once_and_only_its_status_comes_back() =
        runTest {
            val repository = FakeRelay(redirect)
            val model = SignInBrowserModel(repository, "ses_1", "au_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()
            val browsing = assertIs<SignInState.Browsing>(model.state.value)
            assertEquals("login.example.com", browsing.signIn.host)
            assertEquals(WebDecision.Intercept, browsing.policy.decide(callback, WebRequestKind.NAVIGATION))

            model.onIntercept(callback)
            // A page that redirects to the callback twice, before the first post returns.
            model.onIntercept(callback)
            testScheduler.runCurrent()

            assertEquals(listOf("au_1" to callback), repository.posted)
            val delivered = assertIs<SignInState.Delivered>(model.state.value)
            assertEquals(302, delivered.upstreamStatus)
            assertFalse("placeholder-code" in model.state.value.toString())
        }

    @Test
    fun a_device_code_flow_opens_the_page_and_never_posts() =
        runTest {
            val deviceCode =
                EventPayload.AuthRequired(
                    "au_2",
                    "Example",
                    AuthKind.DEVICE_CODE,
                    "https://login.example.com/device",
                    code = "ABCD-1234",
                )
            val repository = FakeRelay(deviceCode)
            val model = SignInBrowserModel(repository, "ses_1", "au_2", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()

            val browsing = assertIs<SignInState.Browsing>(model.state.value)
            assertEquals("ABCD-1234", browsing.signIn.code)
            model.onIntercept(callback)
            testScheduler.runCurrent()

            assertEquals(emptyList(), repository.posted)
            assertIs<SignInState.Browsing>(model.state.value)
        }

    @Test
    fun a_device_code_sign_in_that_completes_while_open_reads_as_signed_in() =
        runTest {
            val deviceCode =
                EventPayload.AuthRequired(
                    "au_2",
                    "Example",
                    AuthKind.DEVICE_CODE,
                    "https://login.example.com/device",
                    code = "ABCD-1234",
                )
            val repository = FakeRelay(deviceCode)
            val model = SignInBrowserModel(repository, "ses_1", "au_2", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()
            assertIs<SignInState.Browsing>(model.state.value)

            repository.add(EventPayload.AuthResolved("au_2", AuthOutcome.COMPLETED))
            testScheduler.runCurrent()

            assertEquals(SignInState.SignedIn, model.state.value)
        }

    @Test
    fun a_sign_in_that_ends_while_open_says_how_it_ended() =
        runTest {
            val expected =
                mapOf(
                    AuthOutcome.FAILED to SignInState.Failed(SignInFailure.SIGN_IN_FAILED),
                    AuthOutcome.EXPIRED to SignInState.Failed(SignInFailure.OVER),
                    AuthOutcome.SUPERSEDED to SignInState.Failed(SignInFailure.OVER),
                    AuthOutcome.CANCELLED to SignInState.Failed(SignInFailure.OVER),
                    AuthOutcome.UNKNOWN to SignInState.Failed(SignInFailure.OVER),
                )
            expected.forEach { (outcome, state) ->
                val repository = FakeRelay(redirect)
                val model = SignInBrowserModel(repository, "ses_1", "au_1", bridge, backgroundScope)
                model.start()
                testScheduler.runCurrent()
                repository.add(EventPayload.AuthResolved("au_1", outcome))
                testScheduler.runCurrent()
                assertEquals(state, model.state.value, "$outcome")
            }
        }

    @Test
    fun a_sign_in_url_the_policy_would_not_load_never_opens() =
        runTest {
            val unsafe = redirect.copy(url = "http://login.example.com/authorize")
            val model = SignInBrowserModel(FakeRelay(unsafe), "ses_1", "au_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()

            assertEquals(SignInState.Failed(SignInFailure.UNSAFE_URL), model.state.value)
        }

    @Test
    fun a_sign_in_that_ends_while_open_closes_the_browser_and_a_refusal_keeps_its_reason() =
        runTest {
            val repository = FakeRelay(redirect)
            val model = SignInBrowserModel(repository, "ses_1", "au_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()
            repository.add(EventPayload.AuthResolved("au_1", AuthOutcome.SUPERSEDED))
            testScheduler.runCurrent()
            assertEquals(SignInState.Failed(SignInFailure.OVER), model.state.value)

            val used =
                FakeRelay(redirect).apply {
                    callbackResult =
                        CommandResult.Failed(AuthRelayErrorCodes.AUTH_ALREADY_USED, "x")
                }
            val second = SignInBrowserModel(used, "ses_1", "au_1", bridge, backgroundScope)
            second.start()
            testScheduler.runCurrent()
            second.onIntercept(callback)
            testScheduler.runCurrent()
            assertEquals(SignInState.Failed(SignInFailure.ALREADY_USED), second.state.value)
        }

    @Test
    fun a_forged_callback_is_never_posted_and_a_refusal_lets_you_retry() =
        runTest {
            val withState = redirect.copy(url = "$signInUrl&state=s1")
            val repository =
                FakeRelay(withState).apply { callbackResult = CommandResult.Failed("some_new_code", "x") }
            val model = SignInBrowserModel(repository, "ses_1", "au_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()

            // A page that sends the browser to the callback port with a state of its own making.
            model.onIntercept("http://localhost:49152/cb?code=placeholder-code&state=forged")
            model.onIntercept("http://localhost:49152/elsewhere?code=placeholder-code&state=s1")
            testScheduler.runCurrent()
            assertEquals(emptyList(), repository.posted)
            assertIs<SignInState.Browsing>(model.state.value)

            model.onIntercept(callback)
            testScheduler.runCurrent()
            val again = assertIs<SignInState.Browsing>(model.state.value)
            assertEquals(SignInFailure.REFUSED, again.retry)

            repository.callbackResult = CommandResult.Ok(AuthCallbackResponse(true, 302))
            model.onIntercept(callback)
            testScheduler.runCurrent()
            assertEquals(2, repository.posted.size)
            assertIs<SignInState.Delivered>(model.state.value)
        }

    @Test
    fun a_preview_opens_its_ticketed_url_and_never_the_announced_one() =
        runTest {
            val repository = FakeRelay(preview)
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            model.resume()
            testScheduler.runCurrent()

            val open = assertIs<PreviewState.Open>(model.state.value)
            assertEquals("https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t1", open.ticketUrl)
            assertEquals(WebOrigin("https", "rafiq-server.example.ts.net", 8443), open.policy.previewOrigin)
            assertEquals(listOf("pv_1"), repository.opened)
            assertFalse("ticket" in open.toString())
        }

    @Test
    fun a_browser_that_comes_back_asks_for_a_new_ticket_and_never_reuses_the_spent_one() =
        runTest {
            val repository = FakeRelay(preview)
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()
            model.resume()
            testScheduler.runCurrent()
            assertEquals(listOf("pv_1"), repository.opened)

            // The activity is recreated on a fold: the browser leaves, then comes back.
            model.onBrowserLeft()
            assertEquals(PreviewState.Loading, model.state.value)
            repository.ticketUrl = "https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t2"
            model.resume()
            testScheduler.runCurrent()

            assertEquals(listOf("pv_1", "pv_1"), repository.opened)
            val open = assertIs<PreviewState.Open>(model.state.value)
            assertTrue(open.ticketUrl.endsWith("ticket=t2"))
        }

    @Test
    fun a_preview_asked_for_at_a_path_lands_there_with_every_ticket() =
        runTest {
            val repository = FakeRelay(preview)
            val model =
                PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope, path = "/settings?tab=2")
            model.start()
            model.resume()
            testScheduler.runCurrent()
            // A fold recreates the browser, and the new ticket goes back to the same page.
            model.onBrowserLeft()
            model.resume()
            testScheduler.runCurrent()

            assertEquals(listOf("/settings?tab=2", "/settings?tab=2"), repository.paths)
        }

    @Test
    fun a_ticket_for_another_origin_is_not_loaded_and_an_ended_preview_closes() =
        runTest {
            val elsewhere =
                FakeRelay(preview).apply {
                    ticketUrl =
                        "https://rafiq-server.example.ts.net:10000/__rafiq/enter?ticket=t1"
                }
            val model = PreviewBrowserModel(elsewhere, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            model.resume()
            testScheduler.runCurrent()
            assertEquals(PreviewState.Closed(PreviewClosed.UNSAFE_URL), model.state.value)

            val repository = FakeRelay(preview)
            val open = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            open.start()
            open.resume()
            testScheduler.runCurrent()
            repository.add(EventPayload.PreviewEnded("pv_1"))
            testScheduler.runCurrent()
            assertEquals(PreviewState.Closed(PreviewClosed.ENDED), open.state.value)
        }

    @Test
    fun a_preview_off_screen_asks_for_no_ticket() =
        runTest {
            val repository = FakeRelay(preview)
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            testScheduler.runCurrent()
            assertEquals(emptyList(), repository.opened)
            model.resume()
            testScheduler.runCurrent()
            assertEquals(listOf("pv_1"), repository.opened)

            // Another screen covers the browser, and the session moves on underneath.
            model.onBrowserLeft()
            repository.add(
                EventPayload.PreviewAvailable("pv_2", "https://rafiq-server.example.ts.net:8444/", "api", 8080),
            )
            testScheduler.runCurrent()

            assertEquals(listOf("pv_1"), repository.opened)
            assertEquals(PreviewState.Loading, model.state.value)
        }

    @Test
    fun a_ticket_that_lapsed_before_it_was_loaded_is_asked_for_again_on_resume() =
        runTest {
            var nowMs = 0L
            val repository = FakeRelay(preview).apply { held = CompletableDeferred() }
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope) { nowMs }
            model.start()
            model.resume()
            testScheduler.runCurrent()
            // The browser leaves while the ticket is on its way, so it arrives with no browser to load it.
            model.onBrowserLeft()
            repository.held?.complete(Unit)
            testScheduler.runCurrent()
            assertIs<PreviewState.Open>(model.state.value)

            nowMs = repository.expiresAtMs
            repository.ticketUrl = "https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t2"
            model.resume()
            testScheduler.runCurrent()

            assertEquals(listOf("pv_1", "pv_1"), repository.opened)
            assertTrue(assertIs<PreviewState.Open>(model.state.value).ticketUrl.endsWith("ticket=t2"))
        }

    @Test
    fun a_ticket_still_valid_on_resume_is_loaded_without_asking_again() =
        runTest {
            val repository = FakeRelay(preview).apply { held = CompletableDeferred() }
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope) { 59_999 }
            model.start()
            model.resume()
            testScheduler.runCurrent()
            model.onBrowserLeft()
            repository.held?.complete(Unit)
            testScheduler.runCurrent()

            model.resume()
            testScheduler.runCurrent()

            assertEquals(listOf("pv_1"), repository.opened)
            assertTrue(assertIs<PreviewState.Open>(model.state.value).ticketUrl.endsWith("ticket=t1"))
        }

    @Test
    fun a_refused_ticket_load_fails_with_a_retry_that_asks_for_a_new_ticket() =
        runTest {
            val repository = FakeRelay(preview)
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            model.resume()
            testScheduler.runCurrent()

            // A 404 from the preview's own page is the preview's business.
            model.onMainFrameHttpError("https://rafiq-server.example.ts.net:8443/missing")
            assertIs<PreviewState.Open>(model.state.value)

            model.onMainFrameHttpError("https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t1")
            val closed = assertIs<PreviewState.Closed>(model.state.value)
            assertEquals(PreviewClosed.FAILED, closed.reason)
            assertTrue(closed.reason.retryable)

            repository.ticketUrl = "https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t2"
            model.retry()
            testScheduler.runCurrent()
            assertEquals(listOf("pv_1", "pv_1"), repository.opened)
            assertTrue(assertIs<PreviewState.Open>(model.state.value).ticketUrl.endsWith("ticket=t2"))
        }

    @Test
    fun an_ended_preview_offers_no_retry() =
        runTest {
            val repository = FakeRelay(preview)
            val model = PreviewBrowserModel(repository, "ses_1", "pv_1", bridge, backgroundScope)
            model.start()
            model.resume()
            testScheduler.runCurrent()
            repository.add(EventPayload.PreviewEnded("pv_1"))
            testScheduler.runCurrent()

            model.retry()
            testScheduler.runCurrent()

            assertEquals(PreviewState.Closed(PreviewClosed.ENDED), model.state.value)
            assertEquals(listOf("pv_1"), repository.opened)
        }

    /** A repository with one session that holds [first], recording what the browsers send. */
    private class FakeRelay(
        first: EventPayload,
    ) : SessionRepository {
        private val session = Session("ses_1", "fake", "/work/weather-app", "weather-app", AgentState.WORKING, 1, 1)
        private var payloads =
            listOf(
                EventPayload.SessionUpdated(session),
                EventPayload.ThreadUpdated(
                    AgentThread("main", "ses_1", null, ThreadKind.MAIN, "Main", AgentState.WORKING),
                ),
                first,
            )
        private val state = MutableStateFlow(fold())
        val posted = mutableListOf<Pair<String, String>>()
        val opened = mutableListOf<String>()
        val paths = mutableListOf<String>()
        var callbackResult: CommandResult<AuthCallbackResponse> = CommandResult.Ok(AuthCallbackResponse(true, 302))
        var ticketUrl = "https://rafiq-server.example.ts.net:8443/__rafiq/enter?ticket=t1"
        val expiresAtMs = 60_000L

        // When set, a ticket answer waits until it completes, as one still on its way.
        var held: CompletableDeferred<Unit>? = null

        fun add(payload: EventPayload) {
            payloads = payloads + payload
            state.value = fold()
        }

        private fun fold(): SessionScreenState =
            SessionReducer.fold(
                "ses_1",
                payloads.mapIndexed {
                    index,
                    payload,
                    ->
                    Event("ses_1", index + 1L, 0, payload)
                },
            )

        override fun session(sessionId: String): Flow<SessionScreenState> = state

        override suspend fun postAuthCallback(
            authId: String,
            url: String,
        ): CommandResult<AuthCallbackResponse> = callbackResult.also { posted += authId to url }

        override suspend fun openPort(
            sessionId: String,
            port: Int,
        ): CommandResult<PortOpen> = CommandResult.NotFound

        override suspend fun closePreview(previewId: String): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun startSignIn(
            sessionId: String,
            url: String,
        ): CommandResult<SignInStart> = CommandResult.NotFound

        override suspend fun openPreview(
            previewId: String,
            path: String,
        ): CommandResult<PreviewOpenResponse> {
            opened += previewId
            paths += path
            val url = ticketUrl
            held?.await()
            return CommandResult.Ok(PreviewOpenResponse(url, expiresAtMs))
        }

        override val connection: StateFlow<ConnectionState> = MutableStateFlow(ConnectionState.Live)

        override fun sessions(): Flow<List<SessionListItem>> = emptyFlow()

        override suspend fun agents(): CommandResult<List<String>> = CommandResult.NotFound

        override suspend fun createSession(
            agent: String,
            projectPath: String,
            title: String?,
            modeId: String?,
        ): CommandResult<Session> = CommandResult.NotFound

        override suspend fun setMode(
            sessionId: String,
            modeId: String,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun projects(): CommandResult<ProjectsOverview> = CommandResult.NotFound

        override suspend fun projectFolders(path: String): CommandResult<ProjectFolderListing> = CommandResult.NotFound

        override suspend fun prompt(
            sessionId: String,
            text: String,
            clientId: String?,
            imageIds: List<String>,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun uploadImage(
            sessionId: String,
            bytes: ByteArray,
            mimeType: String,
        ): CommandResult<UploadedImage> = CommandResult.NotFound

        override suspend fun hookSetup(sessionId: String): CommandResult<HookSetupPreview> = CommandResult.NotFound

        override suspend fun installHooks(
            sessionId: String,
            previewHash: String,
            addGitExclude: Boolean,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun removeHooks(
            sessionId: String,
            previewHash: String,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun cancel(
            sessionId: String,
            threadId: String,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun approve(
            approvalId: String,
            optionId: String,
            answers: Map<String, String>?,
        ): CommandResult<Unit> = CommandResult.NotFound

        override suspend fun terminalHistory(
            sessionId: String,
            window: Int?,
            lines: Int,
        ): CommandResult<TerminalHistory> = CommandResult.NotFound
    }
}
