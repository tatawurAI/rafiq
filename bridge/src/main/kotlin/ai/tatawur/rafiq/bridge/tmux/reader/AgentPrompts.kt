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
        if (trimmed.isBlank() || trimmed.startsWith(TASK_NOTICE)) return Prompt.Hidden
        var at = 0
        val notes = mutableListOf<AgentNote>()
        var wrapped = false
        while (true) {
            val block = nextBlock(trimmed, at) ?: break
            wrapped = true
            block.note?.let(notes::add)
            at = block.end
        }
        val rest = trimmed.substring(at).trim().ifEmpty { null }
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

    /** The wrapped message that starts at [from], after any white space, or null when none starts there. */
    private fun nextBlock(
        text: String,
        from: Int,
    ): Block? {
        val open = OPEN.matchAt(text, skipSpace(text, from)) ?: return null
        val tag = open.groupValues[1]
        // A wrapper that never closes is not a message from another agent.
        return text.indexOf("</$tag>", open.range.last + 1).takeIf { it >= 0 }?.let { close ->
            val body = text.substring(open.range.last + 1, close).trim()
            val attributes = ATTRIBUTE.findAll(open.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
            val note = if (isIdleNotice(body)) null else AgentNote(senderOf(attributes), body)
            Block(note, close + tag.length + CLOSE_EXTRA)
        }
    }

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

    private const val TASK_NOTICE = "<task-notification>"
    private const val IDLE_NOTICE = "idle_notification"
    private const val NO_SENDER = "another agent"
    private const val MAX_NAME = 60

    // `</` and `>` around the tag's name.
    private const val CLOSE_EXTRA = 3
    private val OPEN =
        Regex("<(agent-message|teammate-message|cross-session-message)((?:\\s+[\\w-]+=\"[^\"]*\")*)\\s*>")
    private val ATTRIBUTE = Regex("([\\w-]+)=\"([^\"]*)\"")
    private val SENDER_ATTRIBUTES = listOf("from", "teammate_id")
    private val MARKDOWN = setOf('*', '_', '`', '[', ']', '<', '>', '#', '\\')
}
