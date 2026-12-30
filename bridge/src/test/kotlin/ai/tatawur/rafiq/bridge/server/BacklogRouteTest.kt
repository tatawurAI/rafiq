package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.protocol.Event
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.api.SessionBacklog
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Timeout(60)
class BacklogRouteTest {
    @TempDir
    lateinit var dir: Path

    private val hidden = mutableSetOf<String>()
    private val fixture by lazy { BridgeFixture(dir.resolve("data"), visibility = { it !in hidden }) }
    private val project: String by lazy { Files.createDirectory(dir.resolve("weather-app")).toString() }

    @AfterEach
    fun closeFixture() = fixture.close()

    private fun ApplicationTestBuilder.client(): HttpClient {
        application { bridgeModule("test", fixture.log, fixture.sessions, testSecurity(), devPage = false) }
        return createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") } }
    }

    private suspend fun HttpResponse.backlog() =
        protocolJson.decodeFromString(SessionBacklog.serializer(), bodyAsText())

    private fun reply(text: String) = EventPayload.Message(text, "main", MessageRole.AGENT)

    @Test
    fun the_backlog_is_one_sessions_events_after_the_seq_and_never_anothers() =
        testApplication {
            val http = client()
            val weather = fixture.sessions.create("fake", project, null).id
            val docs = fixture.sessions.create("fake", project, null).id
            // Interleaved, so the two sessions' events sit side by side in the log.
            repeat(5) {
                fixture.log.append(weather, reply("weather-$it"))
                fixture.log.append(docs, reply("docs-$it"))
            }
            val all = fixture.log.after(weather, 0, Int.MAX_VALUE)

            val whole = http.get("/sessions/$weather/events").backlog()
            val tail = http.get("/sessions/$weather/events?after=${all[2].seq}").backlog()

            assertEquals(all, whole.events)
            assertTrue(whole.events.all { it.sessionId == weather })
            assertEquals(all.last().seq, whole.lastSeq)
            assertEquals(false, whole.more)
            assertEquals(all.drop(3), tail.events)
            val caughtUp = http.get("/sessions/$weather/events?after=${all.last().seq}").backlog()
            assertEquals(SessionBacklog(emptyList(), all.last().seq, more = false), caughtUp)
        }

    @Test
    fun the_backlog_takes_the_same_checks_as_the_socket() =
        testApplication {
            val http = client()
            val secret = fixture.sessions.create("fake", project, null).id
            hidden += secret

            assertEquals(HttpStatusCode.NotFound, http.get("/sessions/$secret/events").status)
            assertEquals(HttpStatusCode.NotFound, http.get("/sessions/ses_nope/events").status)
            assertEquals(HttpStatusCode.BadRequest, http.get("/sessions/$secret/events?after=-1").status)
            val anonymous = createClient {}
            assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/sessions/$secret/events").status)
        }

    @Test
    fun the_backlog_is_gzipped_for_a_client_that_accepts_it() =
        testApplication {
            val http = client()
            val weather = fixture.sessions.create("fake", project, null).id
            repeat(50) { fixture.log.append(weather, reply("A reply that repeats itself, number $it.")) }

            val response = http.get("/sessions/$weather/events") { header(HttpHeaders.AcceptEncoding, "gzip") }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
        }

    @Test
    fun a_capped_backlog_says_there_is_more_and_the_rest_follows_once() =
        runBlocking {
            val weather = fixture.sessions.create("fake", project, null).id
            repeat(10) { fixture.log.append(weather, reply("weather-$it")) }
            val all = fixture.log.after(weather, 0, Int.MAX_VALUE)
            val reader = BacklogReader(fixture.log, maxEvents = 4, pageSize = 3)

            val pages = mutableListOf<SessionBacklog>()
            var after = 0L
            do {
                val page = reader.read(weather, after).also { pages += it }
                after = page.lastSeq
            } while (page.more)

            assertEquals(all.chunked(4), pages.map { it.events })
            assertEquals(pages.map { true }.dropLast(1) + false, pages.map { it.more })
        }

    @Test
    fun byte_capped_pages_stay_within_the_cap_as_the_answer_encodes_them_and_cover_every_event_once() =
        runBlocking {
            val weather = fixture.sessions.create("fake", project, null).id
            // Short events, where the fields around each payload weigh the most, and text that is more than one
            // byte a character in UTF-8.
            repeat(200) { fixture.log.append(weather, reply("Wetter in Zürich ☀️ number $it")) }
            val all = fixture.log.after(weather, 0, Int.MAX_VALUE)
            val cap = 4_000L
            val reader = BacklogReader(fixture.log, maxBytes = cap)

            val pages = mutableListOf<SessionBacklog>()
            var after = 0L
            do {
                val page = reader.read(weather, after).also { pages += it }
                after = page.lastSeq
            } while (page.more)

            assertEquals(all, pages.flatMap { it.events })
            for (page in pages) {
                val encoded =
                    page.events.sumOf {
                        protocolJson
                            .encodeToString(Event.serializer(), it)
                            .encodeToByteArray()
                            .size
                            .toLong()
                    }
                assertTrue(encoded <= cap, "a page of ${page.events.size} events is $encoded bytes")
            }
            assertTrue(pages.size > 1, "the cap never applied")
        }

    @Test
    fun a_byte_capped_backlog_still_sends_an_event_larger_than_the_cap() =
        runBlocking {
            val weather = fixture.sessions.create("fake", project, null).id
            repeat(3) { fixture.log.append(weather, reply("x".repeat(500))) }
            val all = fixture.log.after(weather, 0, Int.MAX_VALUE)
            val reader = BacklogReader(fixture.log, maxBytes = 100)

            val first = reader.read(weather, 0)

            assertEquals(listOf(all.first()), first.events)
            assertTrue(first.more)
        }
}
