package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.PromptRequest
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlin.test.Test
import kotlin.test.assertEquals

/** The image upload answer and the prompt's image ids: the wire shape both ends read, and an older app's prompt. */
class ImagesWireTest {
    @Test
    fun an_upload_answer_has_the_wire_shape_the_app_reads() {
        val uploaded = UploadedImage("img-1", "image/png", sizeBytes = 2048, expiresAtMs = 1_700_000_000_000)

        val json = protocolJson.encodeToString(UploadedImage.serializer(), uploaded)

        assertEquals(
            """{"image_id":"img-1","mime_type":"image/png","size_bytes":2048,"expires_at_ms":1700000000000}""",
            json,
        )
        assertEquals(uploaded, protocolJson.decodeFromString(UploadedImage.serializer(), json))
    }

    @Test
    fun a_prompt_carries_its_image_ids_and_one_from_an_older_app_has_none() {
        val withImage = PromptRequest(text = "What is wrong here?", clientId = "c-1", imageIds = listOf("img-1"))

        assertEquals(
            """{"text":"What is wrong here?","client_id":"c-1","image_ids":["img-1"]}""",
            protocolJson.encodeToString(PromptRequest.serializer(), withImage),
        )
        assertEquals(
            """{"text":"hi"}""",
            protocolJson.encodeToString(PromptRequest.serializer(), PromptRequest(text = "hi")),
            "a prompt without images is sent exactly as before",
        )
        assertEquals(null, protocolJson.decodeFromString(PromptRequest.serializer(), """{"text":"hi"}""").imageIds)
    }
}
