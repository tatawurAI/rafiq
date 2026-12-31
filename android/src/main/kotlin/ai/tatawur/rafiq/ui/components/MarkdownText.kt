package ai.tatawur.rafiq.ui.components

import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBackground
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownColors
import com.mikepenz.markdown.model.MarkdownDimens
import com.mikepenz.markdown.model.MarkdownState
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * CommonMark text in the app's type and colours.
 *
 * Parsing runs off the main thread. While a streaming message grows, the previous rendering stays
 * on screen until the new one is ready, so the bubble never collapses to empty between deltas and
 * the list around it does not jump.
 *
 * Text first drawn with [streaming] set is parsed block by block as it grows ([GrowingMarkdown]): a
 * block that later text can no longer change keeps its rendering, and each delta parses and draws only
 * the last block or two. A text that is rewritten or cut short starts again, and the old rendering
 * stays until the new one is ready. When [streaming] ends, the whole text is parsed once as for any
 * finished message, and the streamed rendering stays until that parse is done. Text first drawn
 * finished takes none of this, and draws from one whole parse as before.
 *
 * A link opens through [androidx.compose.ui.platform.LocalUriHandler] when tapped, and goes to
 * [LocalLinkLongPress] when held, in paragraphs, headings, lists, quotes and tables.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = RafiqTheme.colors.text,
    streaming: Boolean = false,
) {
    val look = markdownLook(color)
    // Decided once. A Boolean is not allocated, so a finished message pays only for this slot. A message first drawn
    // finished that starts streaming again draws as before, from the whole parse.
    val streamedHere = remember { streaming }
    if (streamedHere) {
        StreamingMarkdown(markdown, streaming, look, modifier)
    } else {
        WholeMarkdown(rememberMarkdownState(content = markdown, retainState = true), look, modifier)
    }
}

@Composable
private fun WholeMarkdown(
    state: MarkdownState,
    look: MarkdownLook,
    modifier: Modifier,
) = Markdown(
    markdownState = state,
    modifier = modifier,
    colors = look.colors,
    typography = look.typography,
    dimens = look.dimens,
    components = look.components,
)

/**
 * A message that streamed: drawn from its [GrowingMarkdown] while there is one, and from the whole parse otherwise,
 * as [markdownSource] decides. The whole parse runs only while it may be drawn.
 */
@Composable
private fun StreamingMarkdown(
    markdown: String,
    streaming: Boolean,
    look: MarkdownLook,
    modifier: Modifier,
    parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val growing = remember { mutableStateOf(if (streaming) firstGrowing(markdown) else null) }
    val latest by rememberUpdatedState(markdown)
    LaunchedEffect(streaming) {
        if (streaming) feedGrowing(snapshotFlow { latest }, parseDispatcher, { growing.value }, { growing.value = it })
    }
    val live = growing.value
    val whole = if (live == null || !streaming) rememberMarkdownState(content = markdown, retainState = true) else null
    val source = markdownSource(streaming, hasGrowing = live != null, whole = whole?.state?.collectAsState()?.value)
    if (source == MarkdownSource.WHOLE && whole != null) {
        WholeMarkdown(whole, look, modifier)
        // The finished message draws from its whole parse now, so the streamed one can go.
        if (live != null) LaunchedEffect(live) { growing.value = null }
    } else if (live != null) {
        // A new state is a rewritten text. Its nodes index its own text, so nothing drawn from the old one may stay.
        key(live) {
            Markdown(
                streamingMarkdownState = live,
                modifier = modifier,
                colors = look.colors,
                typography = look.typography,
                dimens = look.dimens,
                components = look.components,
            )
        }
    }
}

/** The app's colours, type and block components for Markdown, shared by the finished and the streaming renderings. */
private class MarkdownLook(
    val colors: MarkdownColors,
    val typography: MarkdownTypography,
    val dimens: MarkdownDimens,
    val components: MarkdownComponents,
)

@Composable
private fun markdownLook(color: Color): MarkdownLook {
    val type = MaterialTheme.typography
    val colors = RafiqTheme.colors
    val body = type.bodyLarge.copy(color = color)
    val code = type.bodyMedium.copy(fontFamily = plexMono, color = colors.text)
    // Inline code has no fill. A span background covers the whole line box, so on wrapped text
    // each box ran into the line below. The mono face in the accent colour sets it apart instead,
    // and without an underline it does not read as a link.
    val inlineCode = type.bodyMedium.copy(fontFamily = plexMono, color = colors.accent, lineHeight = body.lineHeight)
    return MarkdownLook(
        colors =
            markdownColor(
                text = color,
                codeBackground = colors.ground,
                inlineCodeBackground = Color.Transparent,
                dividerColor = colors.border,
                tableBackground = colors.surface,
            ),
        typography =
            markdownTypography(
                // Chat headings stay close to body size: a reply is not a document.
                h1 = type.titleLarge.copy(color = color),
                h2 = type.titleMedium.copy(color = color),
                h3 = type.titleMedium.copy(color = color),
                h4 = type.titleSmall.copy(color = color),
                h5 = type.titleSmall.copy(color = color),
                h6 = type.titleSmall.copy(color = color),
                text = body,
                paragraph = body,
                ordered = body,
                bullet = body,
                list = body,
                code = code,
                inlineCode = inlineCode,
                quote = type.bodyMedium.copy(color = colors.textSecondary),
                // Tables are dense: the smaller body size fits more of a wide one on screen.
                table = type.bodyMedium.copy(color = color),
                textLink =
                    TextLinkStyles(
                        style = SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline),
                    ),
            ),
        dimens = markdownDimens(codeBackgroundCornerSize = RafiqTheme.spacing.small),
        components = linkedComponents,
    )
}

private val linkedComponents: MarkdownComponents =
    markdownComponents(
        paragraph = LinkedMarkdownComponents.paragraph,
        heading1 = LinkedMarkdownComponents.heading1,
        heading2 = LinkedMarkdownComponents.heading2,
        heading3 = LinkedMarkdownComponents.heading3,
        heading4 = LinkedMarkdownComponents.heading4,
        heading5 = LinkedMarkdownComponents.heading5,
        heading6 = LinkedMarkdownComponents.heading6,
        setextHeading1 = LinkedMarkdownComponents.setextHeading1,
        setextHeading2 = LinkedMarkdownComponents.setextHeading2,
        codeFence = { MarkdownCodeFence(it.content, it.node, it.typography.code, block = codeBlock) },
        codeBlock = { MarkdownCodeBlock(it.content, it.node, it.typography.code, block = codeBlock) },
        checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
        table = { ScrollingTable(it.content, it.node, it.typography.table) },
    )

private val codeBlock: @Composable (String, String?, TextStyle) -> Unit = { code, _, style ->
    ScrollingCode(
        code,
        style,
    )
}

/**
 * A code block that keeps every line whole and scrolls sideways, with the edge that has more code
 * past it faded, so a long line reads as "scroll for more" and not as cut off. Code is never wrapped:
 * a wrapped line would read as two.
 */
@Composable
private fun ScrollingCode(
    code: String,
    style: TextStyle,
) {
    val spacing = RafiqTheme.spacing
    val scroll = rememberScrollState()
    MarkdownCodeBackground(
        color = RafiqTheme.colors.ground,
        shape = RoundedCornerShape(spacing.small),
        modifier = Modifier.fillMaxWidth().padding(vertical = spacing.small),
    ) {
        Text(
            text = code,
            style = style,
            softWrap = false,
            modifier = Modifier.horizontalFadingEdges(scroll).horizontalScroll(scroll).padding(spacing.small),
        )
    }
}

@Preview(name = "Markdown", widthDp = 360)
@Composable
private fun MarkdownTextPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            MarkdownText(
                markdown =
                    """
                    ### Findings
                    The forecast client reads the API key in **two places**. See `forecast/Client.kt`. The API returns
                    `temperature_unit`, `wind_speed_unit` and `precipitation_unit` on every hourly entry.

                    - `Client.kt` holds the canonical value
                    - `Cache.kt` duplicates it

                    ```kotlin
                    val forecast = client.fetch(city = "Lisbon")
                    val fruits = listOf("apple", "banana", "cherry", "damson", "elderberry", "fig", "grape")
                    ```
                    """.trimIndent(),
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}

@Preview(name = "Markdown wide table", widthDp = 360)
@Composable
private fun MarkdownTableWidePreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            MarkdownText(
                markdown =
                    """
                    | File | Change | Risk | Tests |
                    |:--|:--|:-:|--:|
                    | `forecast/Client.kt` | Reads the API key once at start-up instead of on every request | **Low** | 12 |
                    | `forecast/Cache.kt` | Drops the duplicate key and keys entries by city and hour | Medium | 4 |
                    | `README.md` | Documents the new [settings](https://example.com/settings) | Low | 0 |
                    """.trimIndent(),
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}

@Preview(name = "Markdown narrow table", widthDp = 360)
@Composable
private fun MarkdownTableNarrowPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            MarkdownText(
                markdown =
                    """
                    | City | High |
                    |---|--:|
                    | Lisbon | 21 |
                    | Porto | 18 |
                    """.trimIndent(),
                modifier = Modifier.padding(RafiqTheme.spacing.medium),
            )
        }
    }
}
