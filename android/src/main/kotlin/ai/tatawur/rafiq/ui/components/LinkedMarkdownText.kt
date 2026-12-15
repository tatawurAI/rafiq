package ai.tatawur.rafiq.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.LocalMarkdownExtendedSpans
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.elements.MarkdownText
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType

/**
 * The renderer's paragraph and heading components, rendered the same way but with a long-press on a link
 * handed to [LocalLinkLongPress]. Every other block keeps the renderer's own component: lists and quotes
 * draw their text through these.
 */
internal object LinkedMarkdownComponents {
    val paragraph: MarkdownComponent = { LinkedMarkdownText(it.content, it.node, it.typography.paragraph) }
    val heading1: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h1) }
    val heading2: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h2) }
    val heading3: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h3) }
    val heading4: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h4) }
    val heading5: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h5) }
    val heading6: MarkdownComponent = { LinkedHeading(it.content, it.node, it.typography.h6) }
    val setextHeading1: MarkdownComponent = {
        LinkedHeading(it.content, it.node, it.typography.h1, MarkdownTokenTypes.SETEXT_CONTENT)
    }
    val setextHeading2: MarkdownComponent = {
        LinkedHeading(it.content, it.node, it.typography.h2, MarkdownTokenTypes.SETEXT_CONTENT)
    }
}

/** A heading, marked as one for accessibility as the renderer's own heading is. */
@Composable
private fun LinkedHeading(
    content: String,
    node: ASTNode,
    style: TextStyle,
    contentChildType: IElementType = MarkdownTokenTypes.ATX_CONTENT,
) = LinkedMarkdownText(content, node, style, Modifier.semantics { heading() }, contentChildType)

/**
 * The inline Markdown of [node], built and drawn as the renderer's `MarkdownParagraph` does, so links keep
 * their style, their tap and their accessibility. It also hands the text's layout to [copyLinkOnLongPress].
 */
@Composable
private fun LinkedMarkdownText(
    content: String,
    node: ASTNode,
    style: TextStyle,
    modifier: Modifier = Modifier,
    contentChildType: IElementType? = null,
) {
    val settings = annotatorSettings()
    val styled =
        buildAnnotatedString {
            pushStyle(style.toSpanStyle())
            buildMarkdownAnnotatedString(content, contentChildType?.let(node::findChildOfType) ?: node, settings)
            pop()
        }
    val laidOut = remember { LaidOut() }
    MarkdownText(
        content = styled,
        node = node,
        modifier =
            modifier.copyLinkOnLongPress(LocalLinkLongPress.current) {
                // The renderer splits text around a large image into several pieces, each with its own layout,
                // and this modifier then sits on the column around them. Only a layout of the whole text maps.
                laidOut.result?.takeIf { it.layoutInput.text.text == styled.text }
            },
        style = style,
        onTextLayout = { result, _ -> laidOut.result = result },
        sourceContent = content,
        extendedSpans = LocalMarkdownExtendedSpans.current.extendedSpans?.invoke(),
    )
}

/**
 * Holds a text's last layout for a gesture to read. A plain field: the layout changes on every measure, and
 * nothing redraws from it.
 */
internal class LaidOut {
    var result: TextLayoutResult? = null
}
