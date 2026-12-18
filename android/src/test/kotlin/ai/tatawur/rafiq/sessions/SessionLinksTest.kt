package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.client.web.LinkOpener
import ai.tatawur.rafiq.client.web.LinkPrompt
import ai.tatawur.rafiq.client.web.LinkRefusal
import ai.tatawur.rafiq.client.web.LinkTarget
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Inside a session's content, Compose text links and the Markdown renderer open links through `LocalUriHandler`
 * (the renderer's default link listener calls `LocalUriHandler.current.openUri`). The handler [SessionContent]
 * provides must hand every link to the classifier, and open nothing without a session.
 */
class SessionLinksTest {
    // Classifying a link reaches no repository call at all, so any call here is a failure.
    private val untouched =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SessionRepository::class.java)) { _, method, _ ->
            error("A tap reached the repository: ${method.name}")
        } as SessionRepository

    @Test
    fun a_link_in_a_message_reaches_the_classifier_not_the_system() =
        runTest {
            val links = LinkOpener(untouched, "s-1", "studio.example.com", backgroundScope, { _, _ -> })
            val handler = SessionUriHandler(links::onTap)

            handler.openUri("https://nas.local/admin")
            assertEquals(LinkPrompt.Refused("https://nas.local/admin", LinkRefusal.PRIVATE_NETWORK), links.prompt.value)

            handler.openUri("http://localhost:5173/")
            assertEquals(
                LinkPrompt.Confirm("http://localhost:5173/", LinkTarget.LoopbackPort(5173)),
                links.prompt.value,
            )
        }

    @Test
    fun outside_a_session_a_link_opens_nothing() =
        runTest {
            val links = LinkOpener(untouched, "s-1", null, backgroundScope, { _, _ -> })

            SessionUriHandler(null).openUri("https://example.com/")

            assertNull(links.prompt.value)
        }
}
