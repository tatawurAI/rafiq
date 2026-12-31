package ai.tatawur.rafiq.ui.components

import com.mikepenz.markdown.model.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** Which parse a streaming message's Markdown draws from. */
internal enum class MarkdownSource {
    /** The whole text parsed at once, as every finished message is drawn. */
    WHOLE,

    /** The [GrowingMarkdown] parsed block by block as the text arrived. */
    GROWING,
}

/**
 * What a message that streamed draws from. It never draws less than the whole parse would: with no [GrowingMarkdown]
 * yet, or after one failed, it draws the whole parse, as a finished message does. Once streaming ends it keeps the
 * streamed drawing until the whole parse has an answer, a result or an error, so the text does not blank in between.
 *
 * @param hasGrowing whether a [GrowingMarkdown] with a parse is there to draw.
 * @param whole the whole parse's state, or null when none runs.
 */
internal fun markdownSource(
    streaming: Boolean,
    hasGrowing: Boolean,
    whole: State?,
): MarkdownSource =
    when {
        !hasGrowing -> MarkdownSource.WHOLE
        streaming -> MarkdownSource.GROWING
        whole is State.Success || whole is State.Error -> MarkdownSource.WHOLE
        else -> MarkdownSource.GROWING
    }

/**
 * Feeds each of [texts] to the [GrowingMarkdown] that [current] returns, on [dispatcher], and hands the result to
 * [show]. A text that arrives while the last one parses waits, if [texts] conflates, so only the newest is parsed.
 *
 * A parser exception must not take the app down: it hands [show] null, so the message falls back to the whole parse,
 * and stops feeding. The exception is not passed on: the whole parse then draws the text and reports its own errors.
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException") // Any parser exception; the whole parse reports its own.
internal suspend fun feedGrowing(
    texts: Flow<String>,
    dispatcher: CoroutineDispatcher,
    current: () -> GrowingMarkdown?,
    show: (GrowingMarkdown?) -> Unit,
    parse: (GrowingMarkdown?, String) -> GrowingMarkdown = { state, text -> state.feedOrRestart(text) },
) {
    try {
        texts.collect { text -> show(withContext(dispatcher) { parse(current(), text) }) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        show(null)
    }
}

/**
 * A [GrowingMarkdown] already holding [markdown], parsed during composition so a reply that has just started draws in
 * its first frame. Null for a text longer than [FIRST_PARSE_ON_MAIN_MAX], and when the parser throws: the whole parse
 * draws it then.
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException") // As in feedGrowing.
internal fun firstGrowing(markdown: String): GrowingMarkdown? =
    if (markdown.length > FIRST_PARSE_ON_MAIN_MAX) {
        null
    } else {
        try {
            null.feedOrRestart(markdown)
        } catch (e: Exception) {
            null
        }
    }

/** How long a streaming reply may be, in characters, for its first parse to run during composition. */
internal const val FIRST_PARSE_ON_MAIN_MAX = 2_000
