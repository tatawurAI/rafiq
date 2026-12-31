package ai.tatawur.rafiq.ui.components

import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.model.StreamingMarkdownState
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.MarkdownFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.EmptyStreamingMarkdownFile

/**
 * The Markdown of a reply that is still arriving, parsed block by block.
 *
 * The parser keeps the blocks that later text can no longer change as they are, and parses again only the tail after
 * them. So each delta costs the length of the last block or two, not of the whole reply, and the stable blocks keep
 * the same nodes from one snapshot to the next, which lets the renderer skip drawing them again.
 *
 * The renderer's own state of this kind parses on the thread that appends and keeps its text in a `StringBuilder` that
 * the screen reads while it grows, and it cannot take a rewritten text. This one is fed the whole text each time, off
 * the main thread, one feed at a time. The screen may read it meanwhile: the text only ever grows, and a snapshot
 * never names a range past the text it was parsed from. A text that does not extend the last one needs a new
 * instance, see [feedOrRestart].
 *
 * What this relies on in multiplatform-markdown-renderer, checked in 0.46.0 (compare again on an upgrade):
 * - `StreamingMarkdownSuccess` draws `stableAst` and then `unstableAstTail` in two positional loops, without keys, so a
 *   stable block keeps its place while the list grows.
 * - `MarkdownElementInternal` is skippable and remembers each block's model on `(node, content, typography)`, so a
 *   block with the same node and the same [content] object is neither rebuilt nor drawn again.
 * - `Markdown(streamingMarkdownState = ...)` collects [snapshot] and reads [content] during composition, and hands
 *   [referenceLinkHandler] to the annotator through `LocalReferenceLinkHandler`.
 */
internal class GrowingMarkdown(
    flavour: MarkdownFlavourDescriptor = GFMFlavourDescriptor(),
) : StreamingMarkdownState {
    private val text = LatestText()
    private val file = EmptyStreamingMarkdownFile(flavour)
    private val snapshots = MutableStateFlow(StreamingMarkdownState.Snapshot(emptyList(), emptyList()))
    private val linkDefinitions = MutableStateFlow<Map<String, String>>(emptyMap())
    private val stableLinks = mutableMapOf<String, String>()
    private var linkedStable = 0

    // One object for the life of this state: the renderer remembers each block's text keyed on it, so a stable block
    // is not built again while the text grows.
    override val content: CharSequence get() = text

    override val snapshot: StateFlow<StreamingMarkdownState.Snapshot> get() = snapshots

    override val links: StateFlow<Map<String, String>> get() = linkDefinitions

    private val definitions = LinkDefinitions()

    override val referenceLinkHandler: ReferenceLinkHandler get() = definitions

    /**
     * Shows [markdown] when it is the text fed so far with more after it, parsing only what changed. Returns false and
     * changes nothing when it is not, for a reply rewritten or cut short. A parser exception leaves the text as it was
     * and goes to the caller, which then drops this state.
     */
    @Synchronized
    fun feed(markdown: String): Boolean {
        val fed = text.value
        if (!markdown.startsWith(fed)) return false
        if (markdown.length > fed.length) {
            file.append(markdown.substring(fed.length))
            // The text before the snapshot, so a reader never sees a node that runs past the text.
            text.value = markdown
            publish()
        }
        return true
    }

    override suspend fun append(markdown: String): StreamingMarkdownState.Snapshot {
        feed(text.value + markdown)
        return snapshots.value
    }

    private fun publish() {
        val stable = file.stableChildren
        val tail = file.unstableTail
        // A block that turned stable is read for link definitions once. The tail can still change, so it is read again.
        while (linkedStable < stable.size) stableLinks.addDefinitions(stable[linkedStable++])
        val links = HashMap(stableLinks)
        tail.forEach { links.addDefinitions(it) }
        if (links != linkDefinitions.value) {
            definitions.replace(links)
            linkDefinitions.value = links
        }
        // Copies: the parser goes on adding to its own lists while the screen reads these.
        snapshots.value = StreamingMarkdownState.Snapshot(stable.toList(), tail.toList())
    }

    /**
     * Adds each `[label]: destination` in [node] by its label, read as the renderer reads a reference link's label, so
     * `[text][label]` finds it.
     */
    private fun MutableMap<String, String>.addDefinitions(node: ASTNode) {
        if (node.type == MarkdownElementTypes.LINK_DEFINITION) {
            val label = node.findChildOfType(MarkdownElementTypes.LINK_LABEL)?.getUnescapedTextInNode(text)
            val destination =
                node.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)?.getUnescapedTextInNode(text)
            if (label != null && destination != null) put(label, destination)
        } else {
            node.children.forEach { addDefinitions(it) }
        }
    }
}

/**
 * The `[label]: destination` definitions of a [GrowingMarkdown], found by a reference link's label as the renderer's
 * own handler finds them, ignoring case. The parse thread swaps in a whole new map, and the screen reads whichever map
 * is current, so neither waits for the other.
 */
private class LinkDefinitions : ReferenceLinkHandler {
    @Volatile
    private var byLabel: Map<String, String> = emptyMap()

    fun replace(definitions: Map<String, String>) {
        byLabel = definitions.mapKeys { it.key.lowercase() }
    }

    override fun store(
        label: String,
        destination: String?,
    ) {
        if (destination != null) byLabel = byLabel + (label.lowercase() to destination)
    }

    // The renderer's own handler answers an unknown label with an empty string, and the annotator expects that.
    override fun find(label: String): String = byLabel[label.lowercase()] ?: ""
}

/**
 * This state with [markdown] fed to it, or a new state holding only [markdown] when [markdown] does not extend what
 * this one holds. A null state starts a new one.
 */
internal fun GrowingMarkdown?.feedOrRestart(markdown: String): GrowingMarkdown =
    this?.takeIf { it.feed(markdown) } ?: GrowingMarkdown().also { it.feed(markdown) }

/**
 * The newest text fed to a [GrowingMarkdown], read by the screen while the next one is parsed. It reads the newest
 * string, which starts with every earlier one, so a node from an older snapshot still finds its own text.
 */
private class LatestText : CharSequence {
    @Volatile
    var value: String = ""

    override val length: Int get() = value.length

    override fun get(index: Int): Char = value[index]

    override fun subSequence(
        startIndex: Int,
        endIndex: Int,
    ): CharSequence = value.subSequence(startIndex, endIndex)

    override fun toString(): String = value
}
