package ai.tatawur.rafiq.bridge.tmux.reader

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Sorts a prompt Claude Code reports by who wrote it. Other agents (teammates, subagents, other local sessions)
 * reach a session as prompts wrapped in `<agent-message>`, `<teammate-message>` or `<cross-session-message>`, and
 * background tasks as `<task-notification>`. Only a prompt that starts with a wrapper is theirs: one you type that
 * quotes a tag further in is still yours.
 */
internal object AgentPrompts {
    /** What a prompt is, for Chat. */
    sealed interface Prompt {
        /** Your own prompt, shown as your message. */
        data class Yours(
            val text: String,
        ) : Prompt

        /**
         * Messages from other agents, each shown as a note from its sender, then [rest], any text of yours after
         * them, or null when there is none.
         */
        data class FromAgents(
            val notes: List<AgentNote>,
            val rest: String?,
        ) : Prompt

        /** Nothing to show: an empty prompt, a background task's notice, or only idle notices. */
        data object Hidden : Prompt
    }

    /** One message from another agent: who sent it, as the wrapper names them, and its text without the tags. */
    data class AgentNote(
        val from: String,
        val text: String,
    ) {
        /** The note as Chat shows it: the sender, then the message. */
        val markdown: String get() = "**From $from**\n\n$text"
    }

    /** Sorts [prompt]. */
    fun read(prompt: String): Prompt {
        val trimmed = prompt.trimStart()
        if (trimmed.isBlank() || isNotAPrompt(trimmed)) return Prompt.Hidden
        var at = 0
        val notes = mutableListOf<AgentNote>()
        var wrapped = false
        while (true) {
            val block = nextBlock(trimmed, at) ?: break
            wrapped = true
            block.note?.let(notes::add)
            at = block.end
        }
        // What follows the messages can be Claude Code's own text, such as a reminder or a command's output.
        val rest = trimmed.substring(at).trim().takeUnless { it.isEmpty() || isNotAPrompt(it) }
        return when {
            !wrapped -> Prompt.Yours(prompt)
            notes.isEmpty() && rest == null -> Prompt.Hidden
            else -> Prompt.FromAgents(notes, rest)
        }
    }

    private class Block(
        val note: AgentNote?,
        val end: Int,
    )

    /**
     * The wrapped message that starts at [from], after any white space, or null when none starts there. A body may
     * quote its own closing tag, so the block ends at the last closing tag before the next wrapper opens. When the
     * body quotes an opening wrapper and nothing closes before it, the block ends at the first closing tag.
     */
    private fun nextBlock(
        text: String,
        from: Int,
    ): Block? {
        val open = OPEN.matchAt(text, skipSpace(text, from)) ?: return null
        val tag = open.groupValues[1]
        val closing = "</$tag>"
        val bodyStart = open.range.last + 1
        val nextOpen = OPEN.find(text, bodyStart)?.range?.first ?: text.length
        val close =
            text.lastIndexOf(closing, nextOpen - closing.length).takeIf { it >= bodyStart }
                ?: text.indexOf(closing, bodyStart).takeIf { it >= 0 }
        // A wrapper that never closes is not a message from another agent.
        return close?.let {
            val body = text.substring(bodyStart, it).trim()
            val attributes =
                ATTRIBUTE.findAll(open.groupValues[2]).associate { a ->
                    a.groupValues[1] to
                        a.groupValues[2]
                }
            val note = if (isIdleNotice(body)) null else AgentNote(senderOf(attributes), body)
            Block(note, it + closing.length)
        }
    }

    /** True when [text] starts with one of Claude Code's own wrappers: a notice, a reminder or a command's output. */
    fun isNotAPrompt(text: String): Boolean = NOT_PROMPTS.any { text.startsWith(it) }

    private fun skipSpace(
        text: String,
        from: Int,
    ): Int {
        var at = from
        while (at < text.length && text[at].isWhitespace()) at++
        return at
    }

    /**
     * The sender's name: printable characters only, so no control characters, bidi marks or Markdown that could
     * pass for Rafiq's own words, and at most [MAX_NAME] characters. A wrapper that names nobody is "another agent".
     */
    private fun senderOf(attributes: Map<String, String>): String {
        val raw = SENDER_ATTRIBUTES.firstNotNullOfOrNull { attributes[it] }.orEmpty()
        val name = unescape(raw).filter { it in ' '..'~' && it !in MARKDOWN }.trim().take(MAX_NAME)
        return name.ifEmpty { NO_SENDER }
    }

    private fun unescape(value: String): String =
        value
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    /** True for a teammate's JSON idle notice, which tells the lead it is waiting and means nothing to you. */
    private fun isIdleNotice(body: String): Boolean {
        if (!body.startsWith("{")) return false
        val type =
            try {
                ((Json.parseToJsonElement(body) as? JsonObject)?.get("type") as? JsonPrimitive)?.content
            } catch (_: SerializationException) {
                null
            }
        return type == IDLE_NOTICE
    }

    private val NOT_PROMPTS =
        listOf(
            "<task-notification>",
            "<system-reminder>",
            "<local-command-",
            "<command-name>",
            "<command-message>",
            "<command-args>",
            "<bash-input>",
            "<bash-stdout>",
            "<bash-stderr>",
        )
    private const val IDLE_NOTICE = "idle_notification"
    private const val NO_SENDER = "another agent"
    private const val MAX_NAME = 60

    // The header runs to the first `>`: an attribute with a stray quote still leaves the wrapper recognised.
    private val OPEN = Regex("<(agent-message|teammate-message|cross-session-message)(?=[\\s>])([^>]*)>")
    private val ATTRIBUTE = Regex("([\\w-]+)=\"([^\"]*)\"")
    private val SENDER_ATTRIBUTES = listOf("from", "teammate_id")
    private val MARKDOWN = setOf('*', '_', '`', '[', ']', '<', '>', '#', '\\')
}
