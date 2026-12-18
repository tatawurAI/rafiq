package ai.tatawur.rafiq.client.web

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.NoticeKind
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.HookSetupPreview
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.ProjectFolderListing
import ai.tatawur.rafiq.protocol.api.ProjectsOverview
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A tapped link opens one way per kind, and only after you confirm: your phone's browser, the port card's path,
 * or the sign-in browser once your server has started the sign-in and its card has arrived. A refusal opens
 * nothing.
 */
class LinkOpenerTest {
    private val signInUrl =
        "https://login.example.com/authorize?state=s1&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb"

    private class Harness(
        scope: TestScope,
    ) {
        val repository = FakeLinks()
        val ports = mutableListOf<Pair<Int, String>>()
        val opens = mutableListOf<LinkOpen>()
        val opener =
            LinkOpener(repository, "s-1", "studio.example.com", scope.backgroundScope, { port, path ->
                ports += port to path
            })
        private val background = scope.backgroundScope
        private var screen: Job? = null

        init {
            show()
        }

        /** The session screen composes and starts collecting opens, as SessionLinkPrompt does. */
        fun show() {
            screen = background.launch { opener.opens.collect { opens += it } }
        }

        /** The session screen goes away: its collector stops. */
        fun leave() {
            screen?.cancel()
            screen = null
        }
    }

    @Test
    fun a_public_page_opens_in_the_phones_browser_after_you_confirm() =
        runTest {
            val h = Harness(this)

            h.opener.onTap("https://example.com/docs")
            assertEquals(
                LinkPrompt.Confirm("https://example.com/docs", LinkTarget.PublicPage("https://example.com/docs")),
                h.opener.prompt.value,
            )
            testScheduler.runCurrent()
            assertEquals(emptyList(), h.opens)

            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(listOf<LinkOpen>(LinkOpen.OutsideBrowser("https://example.com/docs")), h.opens)
            assertNull(h.opener.prompt.value)
        }

    @Test
    fun a_localhost_link_goes_through_the_port_cards_path() =
        runTest {
            val h = Harness(this)

            h.opener.onTap("http://localhost:5173/")
            assertEquals(emptyList(), h.ports)
            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(listOf(5173 to "/"), h.ports)
            assertEquals(emptyList(), h.opens)
            assertNull(h.opener.prompt.value)
        }

    @Test
    fun a_localhost_link_opens_its_preview_at_the_links_own_path() =
        runTest {
            val h = Harness(this)

            h.opener.onTap("http://localhost:5173/settings?tab=2#top")
            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(listOf(5173 to "/settings?tab=2"), h.ports)
        }

    @Test
    fun a_refused_link_says_why_and_never_opens_or_reaches_your_server() =
        runTest {
            val h = Harness(this)

            h.opener.onTap("https://studio.tail1234.ts.net/")
            assertEquals(
                LinkPrompt.Refused("https://studio.tail1234.ts.net/", LinkRefusal.PRIVATE_NETWORK),
                h.opener.prompt.value,
            )
            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(emptyList(), h.opens)
            assertEquals(emptyList(), h.ports)
            assertEquals(emptyList(), h.repository.signIns)
        }

    @Test
    fun a_started_sign_in_opens_its_browser_once_its_card_is_in_the_session() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            testScheduler.runCurrent()
            assertEquals(listOf(signInUrl), h.repository.signIns)
            assertEquals(
                LinkPrompt.Opening(signInUrl, LinkTarget.RedirectSignIn(signInUrl, 8085)),
                h.opener.prompt.value,
            )
            assertEquals(emptyList(), h.opens)

            h.repository.showCard("auth:au-1")
            testScheduler.runCurrent()

            assertEquals(listOf<LinkOpen>(LinkOpen.SignIn("au-1")), h.opens)
            assertNull(h.opener.prompt.value)
        }

    @Test
    fun a_started_sign_in_whose_card_never_arrives_opens_nothing() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            advanceTimeBy(11.seconds)
            testScheduler.runCurrent()

            assertEquals(LinkPrompt.NotOpened(signInUrl, LinkProblem.NoCard), h.opener.prompt.value)
            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun a_sign_in_you_closed_while_it_started_does_not_open() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            h.opener.dismiss()
            h.repository.showCard("auth:au-1")
            testScheduler.runCurrent()

            assertEquals(emptyList(), h.opens)
            assertNull(h.opener.prompt.value)
        }

    @ParameterizedTest
    @EnumSource(SignInRefusal::class)
    fun a_refused_sign_in_says_why_and_opens_nothing(refusal: SignInRefusal) =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Refused(refusal))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(LinkPrompt.NotOpened(signInUrl, LinkProblem.SignInRefused(refusal)), h.opener.prompt.value)
            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun a_sign_in_that_cannot_reach_your_server_says_so() =
        runTest {
            val h = Harness(this)
            val answers =
                listOf(
                    CommandResult.Offline to LinkProblem.Offline,
                    CommandResult.RateLimited(null) to LinkProblem.RateLimited,
                    CommandResult.NotFound to LinkProblem.Failed,
                )
            for ((answer, problem) in answers) {
                h.repository.signInResult = answer
                h.opener.onTap(signInUrl)
                h.opener.confirm()
                testScheduler.runCurrent()
                assertEquals(LinkPrompt.NotOpened(signInUrl, problem), h.opener.prompt.value, "$answer")
                h.opener.dismiss()
            }
            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun a_sign_in_whose_card_arrives_after_you_left_does_not_open_when_you_come_back() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            testScheduler.runCurrent()
            h.leave()
            h.repository.showCard("auth:au-1")
            testScheduler.runCurrent()
            h.show()
            testScheduler.runCurrent()

            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun a_public_page_confirmed_with_no_screen_to_open_it_is_dropped() =
        runTest {
            val h = Harness(this)
            h.leave()
            testScheduler.runCurrent()

            h.opener.onTap("https://example.com/docs")
            h.opener.confirm()
            h.show()
            testScheduler.runCurrent()

            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun leaving_the_screen_stops_the_wait_for_the_card() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            testScheduler.runCurrent()
            assertEquals(1, h.repository.screen.subscriptionCount.value)
            h.opener.screenGone()
            testScheduler.runCurrent()

            // Nothing waits on the session any more, before any card arrives.
            assertEquals(0, h.repository.screen.subscriptionCount.value)
            assertNull(h.opener.prompt.value)
            h.repository.showCard("auth:au-1")
            testScheduler.runCurrent()
            assertEquals(emptyList(), h.opens)
        }

    @Test
    fun a_tap_while_a_sign_in_starts_is_ignored_and_a_second_confirm_starts_nothing() =
        runTest {
            val h = Harness(this)
            h.repository.signInResult = CommandResult.Ok(SignInStart.Started("au-1"))
            val opening = LinkPrompt.Opening(signInUrl, LinkTarget.RedirectSignIn(signInUrl, 8085))

            h.opener.onTap(signInUrl)
            h.opener.confirm()
            testScheduler.runCurrent()
            h.opener.onTap("https://example.com/other")
            assertEquals(opening, h.opener.prompt.value)
            h.opener.confirm()
            testScheduler.runCurrent()

            assertEquals(listOf(signInUrl), h.repository.signIns)
            assertEquals(opening, h.opener.prompt.value)
        }

    @Test
    fun a_page_your_phone_could_not_open_says_so() =
        runTest {
            val h = Harness(this)

            h.opener.openFailed("https://example.com/docs")

            assertEquals(LinkPrompt.CouldNotOpen("https://example.com/docs"), h.opener.prompt.value)
        }

    @Test
    fun a_failed_open_does_not_replace_the_prompt_of_a_newer_link() =
        runTest {
            val h = Harness(this)
            h.opener.onTap("https://example.com/first")
            h.opener.confirm()
            testScheduler.runCurrent()
            h.opener.onTap("https://example.com/second")
            val newer = h.opener.prompt.value

            h.opener.openFailed("https://example.com/first")

            assertEquals(newer, h.opener.prompt.value)
        }

    @Test
    fun only_a_sign_in_link_is_copied_as_sensitive() {
        val page = LinkTarget.PublicPage("https://example.com/")
        assertEquals(false, LinkPrompt.Confirm("https://example.com/", page).holdsSignIn)
        assertEquals(true, LinkPrompt.Confirm(signInUrl, LinkTarget.RedirectSignIn(signInUrl, 8085)).holdsSignIn)
        assertEquals(true, LinkPrompt.NotOpened(signInUrl, LinkProblem.NoCard).holdsSignIn)
        assertEquals(true, LinkPrompt.Refused(signInUrl, LinkRefusal.AMBIGUOUS_SIGN_IN).holdsSignIn)
        assertEquals(false, LinkPrompt.Refused("https://nas.local/", LinkRefusal.PRIVATE_NETWORK).holdsSignIn)
    }

    @Test
    fun a_long_press_copies_a_link_and_opens_nothing() =
        runTest {
            val h = Harness(this)

            for (url in listOf("https://example.com/docs", "http://localhost:5173/", signInUrl)) {
                h.opener.copyOf(url)
                testScheduler.runCurrent()
            }

            assertNull(h.opener.prompt.value)
            assertEquals(emptyList(), h.opens)
            assertEquals(emptyList(), h.ports)
            assertEquals(emptyList(), h.repository.signIns)
        }

    @Test
    fun a_long_press_leaves_the_prompt_on_screen_as_it_was() =
        runTest {
            val h = Harness(this)
            h.opener.onTap("https://example.com/docs")
            val shown = h.opener.prompt.value

            h.opener.copyOf("http://localhost:5173/")

            assertEquals(shown, h.opener.prompt.value)
        }

    @Test
    fun a_long_press_copies_a_sign_in_as_sensitive_and_a_page_as_plain() {
        val opener = LinkOpener(FakeLinks(), "s-1", "studio.example.com", CoroutineScope(Job()), { _, _ -> })
        val ambiguous =
            "https://login.example.com/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb&state=a&state=b"

        assertEquals(LinkCopy(signInUrl, sensitive = true), opener.copyOf(signInUrl))
        assertEquals(LinkCopy(ambiguous, sensitive = true), opener.copyOf(ambiguous))
        assertEquals(LinkCopy("https://example.com/docs", sensitive = false), opener.copyOf("https://example.com/docs"))
        assertEquals(LinkCopy("ftp://example.com/", sensitive = false), opener.copyOf("ftp://example.com/"))
    }

    @Test
    fun a_copied_link_never_shows_its_url_in_logs() {
        assertEquals(
            "LinkCopy(url=<redacted>, sensitive=true)",
            LinkCopy("https://login.example.com/?state=s1", sensitive = true).toString(),
        )
    }

    private class FakeLinks : SessionRepository {
        val screen = MutableStateFlow(SessionScreenState("s-1"))
        var signInResult: CommandResult<SignInStart> = CommandResult.NotFound
        val signIns = mutableListOf<String>()

        fun showCard(key: String) {
            val card = TimelineItem.Notice(key, 1, NoticeKind.AUTH_REQUIRED, "Example", "https://login.example.com/")
            screen.update { it.copy(timelines = mapOf("t-main" to listOf(card))) }
        }

        override suspend fun startSignIn(
            sessionId: String,
            url: String,
        ): CommandResult<SignInStart> = signInResult.also { signIns += url }

        override fun session(sessionId: String): Flow<SessionScreenState> = screen

        override val connection: StateFlow<ConnectionState> = MutableStateFlow(ConnectionState.Live)

        override fun sessions(): Flow<List<SessionListItem>> = emptyFlow()

        override suspend fun openPort(
            sessionId: String,
            port: Int,
        ): CommandResult<PortOpen> = error("Links open ports through the port card's path only")

        override suspend fun closePreview(previewId: String): CommandResult<Unit> = CommandResult.NotFound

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

        override suspend fun postAuthCallback(
            authId: String,
            url: String,
        ): CommandResult<AuthCallbackResponse> = CommandResult.NotFound

        override suspend fun openPreview(
            previewId: String,
            path: String,
        ): CommandResult<PreviewOpenResponse> = CommandResult.NotFound
    }
}
