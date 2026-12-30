package ai.tatawur.rafiq.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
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
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType

/**
 * The renderer's paragraph and heading components, rendered the same way but with a long-press on a link
 * handed to [LocalLinkLongPress]. Every other block keeps the renderer's own component: lists and quotes
 * draw their text through these.
 *
 * These mirror `MarkdownParagraph` and `MarkdownHeader` of multiplatform-markdown-renderer 0.46.0. When the
 * renderer is upgraded, compare them again, so a change in how it builds or draws text is not lost here.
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
 *
 * A streaming reply gives every paragraph a new [content] and [node] on each token. The styled text and its link
 * actions are kept for as long as this paragraph's own text, by [paragraphKey], and the settings stay the same, so
 * only the paragraph that grows is built again.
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
    val source = contentChildType?.let(node::findChildOfType) ?: node
    val styled =
        remember(
            paragraphKey(content, source),
            style,
            settings.linkTextSpanStyle,
            settings.codeSpanStyle,
            settings.highlightSpanStyle,
            settings.annotator,
            settings.referenceLinkHandler,
            settings.linkInteractionListener,
        ) {
            buildAnnotatedString {
                pushStyle(style.toSpanStyle())
                buildMarkdownAnnotatedString(content, source, settings)
                pop()
            }
        }
    val laidOut = remember { LaidOut() }
    val links = LocalLinkLongPress.current
    val linkActions = remember(links, styled) { Modifier.copyLinkActions(links, styled) }
    // The renderer splits text around a large image into several pieces, each with its own layout, and the
    // modifier then sits on the column around them. Only a layout of the whole text maps, and a streaming reply
    // changes that text, so the holder learns it whenever it changes.
    SideEffect { laidOut.whole = styled.text }
    MarkdownText(
        content = styled,
        node = node,
        modifier = modifier.copyLinkOnLongPress(links, laidOut).then(linkActions),
        style = style,
        onTextLayout = { result, _ -> laidOut.result = result },
        sourceContent = content,
        extendedSpans = LocalMarkdownExtendedSpans.current.extendedSpans?.invoke(),
    )
}

/**
 * What the styled text of [node] in [content] depends on: the node's own text. A reference link, `[text][label]`,
 * also depends on a definition that can be anywhere in [content], so a node with one depends on all of it.
 */
internal fun paragraphKey(
    content: String,
    node: ASTNode,
): String = if (node.hasReference()) content else content.substring(node.startOffset, node.endOffset)

private fun ASTNode.hasReference(): Boolean =
    type == MarkdownElementTypes.FULL_REFERENCE_LINK ||
        type == MarkdownElementTypes.SHORT_REFERENCE_LINK ||
        children.any { it.hasReference() }

/**
 * Holds a text's last layout for a gesture to read. Plain fields: the layout changes on every measure, and
 * nothing redraws from it. The gesture keeps this holder, not a value read once, so it always sees the newest.
 */
class LaidOut {
    /** The last layout the text reported. */
    var result: TextLayoutResult? = null

    /** The whole text this holder's gesture covers, when a layout may cover only a piece of it. */
    var whole: String? = null

    /** The last layout, or null when it covers a different text than [whole]. */
    fun current(): TextLayoutResult? =
        result?.takeIf { layout ->
            whole.let {
                it == null ||
                    it == layout.layoutInput.text.text
            }
        }
}
