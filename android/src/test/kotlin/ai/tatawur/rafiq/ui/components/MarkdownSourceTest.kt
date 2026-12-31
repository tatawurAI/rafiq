package ai.tatawur.rafiq.ui.components

import com.mikepenz.markdown.model.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * A message that streamed never draws less than the whole parse would, and a parser that throws while it streams
 * costs only the fast path, not the app.
 */
class MarkdownSourceTest {
    private val success =
        State.Success(
            node = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString("Done."),
            content = "Done.",
            linksLookedUp = true,
        )

    @Test
    fun a_streaming_message_with_no_growing_parse_yet_draws_the_whole_parse() {
        assertEquals(
            MarkdownSource.WHOLE,
            markdownSource(streaming = true, hasGrowing = false, whole = State.Loading()),
        )
    }

    @Test
    fun a_streaming_message_draws_its_growing_parse_once_there_is_one() {
        assertEquals(MarkdownSource.GROWING, markdownSource(streaming = true, hasGrowing = true, whole = null))
    }

    @Test
    fun a_finished_message_keeps_the_streamed_drawing_until_the_whole_parse_is_done() {
        assertEquals(
            MarkdownSource.GROWING,
            markdownSource(streaming = false, hasGrowing = true, whole = State.Loading()),
        )
        assertEquals(MarkdownSource.WHOLE, markdownSource(streaming = false, hasGrowing = true, whole = success))
    }

    // Shown as a finished message with a parse error is shown, not as the streamed text frozen for good.
    @Test
    fun a_finished_message_whose_whole_parse_fails_draws_the_whole_parse() {
        val failed = State.Error(IllegalStateException("parse failed"))

        assertEquals(MarkdownSource.WHOLE, markdownSource(streaming = false, hasGrowing = true, whole = failed))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun a_parser_exception_drops_the_growing_parse_and_stops_feeding() =
        runTest {
            val shown = mutableListOf<GrowingMarkdown?>()
            val fed = mutableListOf<String>()

            feedGrowing(
                texts = flowOf("Run", "Run the", "Run the tests"),
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                current = { shown.lastOrNull() },
                show = { shown += it },
                parse = { state, text ->
                    fed += text
                    if (text == "Run the") error("bad input")
                    state.feedOrRestart(text)
                },
            )

            assertEquals(listOf("Run", "Run the"), fed)
            assertEquals(2, shown.size)
            assertNull(shown.last())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelling_the_feed_is_not_taken_for_a_parser_failure() =
        runTest {
            val shown = mutableListOf<GrowingMarkdown?>()

            assertThrows<CancellationException> {
                feedGrowing(
                    texts = flowOf("Run"),
                    dispatcher = UnconfinedTestDispatcher(testScheduler),
                    current = { null },
                    show = { shown += it },
                    parse = { _, _ -> throw CancellationException("left the screen") },
                )
            }
            assertEquals(emptyList(), shown)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun each_delta_goes_to_the_same_growing_parse() =
        runTest {
            val shown = mutableListOf<GrowingMarkdown?>()

            feedGrowing(
                texts = flowOf("Run", "Run the", "Run the tests"),
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                current = { shown.lastOrNull() },
                show = { shown += it },
            )

            assertEquals(3, shown.size)
            assertSame(shown.first(), shown.last())
            assertEquals("Run the tests", shown.last()?.content.toString())
        }

    @Test
    fun a_reply_too_long_to_parse_during_composition_waits_for_the_background_parse() {
        assertNull(firstGrowing("a".repeat(FIRST_PARSE_ON_MAIN_MAX + 1)))
        assertEquals("Short.", firstGrowing("Short.")?.content.toString())
    }
}
