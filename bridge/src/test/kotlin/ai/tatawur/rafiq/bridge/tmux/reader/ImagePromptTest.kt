package ai.tatawur.rafiq.bridge.tmux.reader

import ai.tatawur.rafiq.bridge.agent.PromptImage
import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.bridge.uploads.ImageType
import ai.tatawur.rafiq.bridge.uploads.ResolvedImage
import ai.tatawur.rafiq.bridge.uploads.StoredImage
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.DeliveryState
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.api.SendRefusal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An image sent from your phone into a Claude pane in tmux (issue #97), through the same send guard as text. */
@OptIn(ExperimentalCoroutinesApi::class)
class ImagePromptTest {
    private val log = FakeReaderLog()
    private val io = FakePaneIo()
    private val statuses = FakeStatuses()
    private val image = image("/home/someone/.cache/rafiq/uploads/0123456789abcdef0123456789abcdef.png")

    private fun TestScope.settle(ms: Long = 10_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private suspend fun TestScope.attached(): ClaudeReader {
        val reader = reader(log, io = io, statuses = statuses)
        reader.onEvent(hook(event("SessionStart", "source" to "startup")))
        settle(10)
        return reader
    }

    /** Shows each paste in the box the way Claude Code does: an image file's path becomes `[Image #N]`. */
    private fun claudeAttachesImages() {
        var box = ""
        var images = 0
        io.onPaste = {
            val pasted = io.pasted.last()
            box += if (pasted.endsWith(".png")) "[Image #${++images}]" else pasted
            io.screen = FakePaneIo.box(box)
        }
    }

    @Test
    fun the_path_is_pasted_on_its_own_before_the_text_and_your_message_shows_the_thumbnail() =
        runTest {
            val reader = attached()
            claudeAttachesImages()

            reader.prompt(SESSION, "What is wrong here?", "c-1", images = listOf(image))
            settle(500)
            reader.onEvent(
                hook(
                    event(
                        "UserPromptSubmit",
                        "prompt" to "[Image #1] What is wrong here?",
                        "prompt_id" to "p-1",
                    ),
                ),
            )
            settle()

            assertEquals(listOf(image.image.path.toString(), " What is wrong here?"), io.pasted)
            assertEquals(1, io.enters.size)
            assertEquals(DeliveryState.DELIVERED, log.all<EventPayload.PromptDelivery>().last().state)
            val mine = log.all<EventPayload.Message>().single { it.role == MessageRole.USER }
            assertEquals(listOf(THUMBNAIL, ContentBlock.Text("What is wrong here?")), mine.content)
        }

    @Test
    fun an_image_with_no_text_is_sent_and_shown_on_its_own() =
        runTest {
            val reader = attached()
            claudeAttachesImages()

            reader.prompt(SESSION, "", "c-1", images = listOf(image))
            settle(500)
            reader.onEvent(hook(event("UserPromptSubmit", "prompt" to "[Image #1]", "prompt_id" to "p-1")))
            settle()

            assertEquals(listOf(image.image.path.toString()), io.pasted)
            assertEquals(
                listOf(THUMBNAIL),
                log.all<EventPayload.Message>().single { it.role == MessageRole.USER }.content,
            )
        }

    @Test
    fun half_typed_text_at_the_desk_still_stops_an_image_before_anything_is_typed() =
        runTest {
            val reader = attached()
            io.screen = FakePaneIo.box("desk half-written line")

            val refused =
                assertFailsWith<SessionException.Conflict> {
                    reader.prompt(
                        SESSION,
                        "look",
                        "c-1",
                        images = listOf(image),
                    )
                }

            assertEquals(SendRefusal.INPUT_NOT_EMPTY, refused.code)
            assertTrue(io.pasted.isEmpty())
        }

    @Test
    fun enter_is_not_pressed_when_the_box_does_not_show_the_image_first() =
        runTest {
            val reader = attached()
            // A box that shows only the text: the image did not arrive, so this is not what the bridge typed.
            io.onPaste = { io.screen = FakePaneIo.box(io.pasted.last().trim()) }

            assertFailsWith<SessionException.Conflict> { reader.prompt(SESSION, "look", "c-1", images = listOf(image)) }

            assertTrue(io.enters.isEmpty())
        }

    @Test
    fun the_box_check_takes_one_mark_per_image_then_the_text_or_a_path_claude_kept_as_text() {
        val path = image.image.path.toString()

        assertTrue(boxShowsPaste(FakePaneIo.box("[Image #3] What is wrong here?"), "What is wrong here?", listOf(path)))
        assertTrue(boxShowsPaste(FakePaneIo.box("[Image #3]"), "", listOf(path)))
        assertTrue(boxShowsPaste(FakePaneIo.box("$path What is"), "What is wrong here?", listOf(path)))
        assertFalse(boxShowsPaste(FakePaneIo.box("What is wrong here?"), "What is wrong here?", listOf(path)))
        assertFalse(boxShowsPaste(FakePaneIo.box("[Image #3] something else"), "What is wrong here?", listOf(path)))
        assertFalse(boxShowsPaste(FakePaneIo.box("[Image #3] stray"), "", listOf(path)))
    }

    private companion object {
        val THUMBNAIL = ContentBlock.Image("data:image/jpeg;base64,AAAA", "image/jpeg")

        fun image(path: String): ResolvedImage {
            val file = Path.of(path)
            val stored = StoredImage("0123456789abcdef0123456789abcdef", SESSION, file, ImageType.PNG, 4, 0, THUMBNAIL)
            return ResolvedImage(stored, PromptImage(file, "image/png", byteArrayOf(1, 2, 3, 4)))
        }
    }
}
