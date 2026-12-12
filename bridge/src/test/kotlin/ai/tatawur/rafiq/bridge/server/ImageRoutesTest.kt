package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.bridge.uploads.ImageUploads
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.MAX_IMAGE_BYTES
import ai.tatawur.rafiq.protocol.api.UploadedImage
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `POST /sessions/{id}/images` and a prompt that names what it stored (issue #97). */
@Timeout(60)
class ImageRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val opened = mutableListOf<BridgeFixture>()
    private val audit = CopyOnWriteArrayList<String>()
    private val uploadDir: Path by lazy { dir.resolve("cache").resolve("rafiq").resolve("uploads") }
    private val project: String by lazy { Files.createDirectory(dir.resolve("weather-app")).toString() }

    @AfterEach
    fun closeFixtures() = opened.forEach(BridgeFixture::close)

    private fun ApplicationTestBuilder.start(token: String = TEST_TOKEN): Pair<BridgeFixture, HttpClient> {
        val uploads = ImageUploads(uploadDir, Dispatchers.IO).also { runBlocking { it.prepare() } }
        val fixture = BridgeFixture(dir.resolve("data"), images = uploads).also(opened::add)
        application {
            bridgeModule(
                "test",
                fixture.log,
                fixture.sessions,
                testSecurity(),
                audit = LoggingAuditLog(audit::add),
                uploads = uploads,
            )
        }
        val http = createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer $token") } }
        return fixture to http
    }

    private suspend fun HttpClient.upload(
        sessionId: String,
        bytes: ByteArray,
        type: ContentType = ContentType.Image.PNG,
    ): HttpResponse =
        post("/sessions/$sessionId/images") {
            contentType(type)
            setBody(bytes)
        }

    private suspend fun HttpClient.prompt(
        sessionId: String,
        body: String,
    ): HttpResponse =
        post("/sessions/$sessionId/prompt") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.code() =
        Json
            .parseToJsonElement(bodyAsText())
            .jsonObject
            .getValue("error")
            .jsonObject
            .getValue("code")
            .jsonPrimitive.content

    private suspend fun HttpResponse.uploaded() =
        protocolJson.decodeFromString(UploadedImage.serializer(), bodyAsText())

    @Test
    fun an_image_is_stored_owner_only_under_a_random_name_and_audited_without_its_contents() =
        testApplication {
            val (fixture, http) = start()
            val session = fixture.sessions.create("fake", project, null)

            val response = http.upload(session.id, png())

            assertEquals(HttpStatusCode.Created, response.status)
            val uploaded = response.uploaded()
            assertEquals("image/png", uploaded.mimeType)
            val file = uploadDir.listDirectoryEntries().single()
            assertEquals("${uploaded.imageId}.png", file.fileName.toString())
            assertTrue(Regex("[0-9a-f]{32}").matches(uploaded.imageId), "a random id, not a name from the request")
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(uploadDir)))
            assertEquals(
                "Image upload: device=legacy session=${session.id} bytes=${uploaded.sizeBytes} " +
                    "type=image/png outcome=stored",
                audit.single(),
            )
        }

    @Test
    fun bytes_that_are_not_an_image_are_refused_whatever_the_header_says() =
        testApplication {
            val (fixture, http) = start()
            val session = fixture.sessions.create("fake", project, null)

            val response = http.upload(session.id, "#!/bin/sh\necho hi\n".toByteArray())

            assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
            assertEquals(ImageErrorCodes.UNSUPPORTED_IMAGE, response.code())
            assertTrue(uploadDir.listDirectoryEntries().isEmpty())
        }

    @Test
    fun an_image_over_the_size_cap_is_refused_and_one_at_the_cap_is_taken() =
        testApplication {
            val (fixture, http) = start()
            val session = fixture.sessions.create("fake", project, null)
            val atCap = png().copyOf(MAX_IMAGE_BYTES.toInt())

            val tooLarge = http.upload(session.id, atCap + byteArrayOf(0))
            val taken = http.upload(session.id, atCap)

            assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
            assertEquals(ImageErrorCodes.IMAGE_TOO_LARGE, tooLarge.code())
            assertEquals(HttpStatusCode.Created, taken.status)
            assertEquals(1, uploadDir.listDirectoryEntries().size)
        }

    @Test
    fun an_upload_without_a_known_device_token_is_refused_and_nothing_is_stored() =
        testApplication {
            val (fixture, _) = start()
            val session = fixture.sessions.create("fake", project, null)
            val stranger = createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer not-a-token") } }

            val response = stranger.upload(session.id, png())

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertTrue(uploadDir.listDirectoryEntries().isEmpty())
            assertTrue(audit.isEmpty())
        }

    @Test
    fun an_upload_to_a_session_that_does_not_exist_is_refused() =
        testApplication {
            val (_, http) = start()

            val response = http.upload("ses_nope", png())

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertTrue(uploadDir.listDirectoryEntries().isEmpty())
        }

    @Test
    fun a_device_that_uploads_too_often_is_told_to_wait() =
        testApplication {
            val (fixture, http) = start()
            val session = fixture.sessions.create("fake", project, null)
            repeat(10) { assertEquals(HttpStatusCode.Created, http.upload(session.id, png()).status) }

            val eleventh = http.upload(session.id, png())

            assertEquals(HttpStatusCode.TooManyRequests, eleventh.status)
            assertEquals(ImageErrorCodes.TOO_MANY_UPLOADS, eleventh.code())
            assertTrue(eleventh.headers[HttpHeaders.RetryAfter] != null)
        }

    @Test
    fun a_prompt_with_an_image_gives_the_agent_its_bytes_and_your_message_a_thumbnail() =
        testApplication {
            val (fixture, http) = start()
            val session = fixture.sessions.create("fake", project, null)
            val bytes = png()
            val id = http.upload(session.id, bytes).uploaded().imageId

            val response = http.prompt(session.id, """{"text":"What is wrong here?","image_ids":["$id"]}""")

            assertEquals(HttpStatusCode.Accepted, response.status)
            val agent = fixture.adapter.started.single()
            val image = agent.promptImages.single().single()
            assertEquals("image/png", image.mimeType)
            assertContentEquals(bytes, image.bytes)
            val mine =
                fixture.log
                    .after(
                        session.id,
                        0,
                        1000,
                    ).map { it.payload }
                    .filterIsInstance<EventPayload.Message>()
                    .single {
                        it.role == MessageRole.USER
                    }
            val thumbnail = assertIs<ContentBlock.Image>(mine.content.first())
            assertTrue(thumbnail.uri.startsWith("data:image/jpeg;base64,"))
            assertEquals(ContentBlock.Text("What is wrong here?"), mine.content.last())
        }

    @Test
    fun a_prompt_naming_another_sessions_image_is_refused_before_anything_is_logged_or_sent() =
        testApplication {
            val (fixture, http) = start()
            val first = fixture.sessions.create("fake", project, null)
            val second = fixture.sessions.create("fake", project, null)
            val id = http.upload(first.id, png()).uploaded().imageId
            val before = fixture.log.after(second.id, 0, 1000).size

            val response = http.prompt(second.id, """{"text":"look","image_ids":["$id"]}""")

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals(ImageErrorCodes.UNKNOWN_IMAGE, response.code())
            assertEquals(before, fixture.log.after(second.id, 0, 1000).size)
            assertTrue(fixture.adapter.started.all { it.prompts.isEmpty() })
        }

    @Test
    fun an_agent_that_takes_no_images_gets_none_and_the_prompt_is_refused() =
        testApplication {
            val (fixture, http) = start()
            fixture.adapter.onStart = { it.takesImages = false }
            val session = fixture.sessions.create("fake", project, null)
            val id = http.upload(session.id, png()).uploaded().imageId

            val response = http.prompt(session.id, """{"text":"look","image_ids":["$id"]}""")

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(ImageErrorCodes.IMAGES_NOT_SUPPORTED, response.code())
            assertFalse(
                fixture.adapter.started
                    .single()
                    .prompts
                    .isNotEmpty(),
            )
        }

    private fun png(): ByteArray {
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }
}
