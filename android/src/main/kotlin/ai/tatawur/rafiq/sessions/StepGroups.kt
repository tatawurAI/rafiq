package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ToolCallStatus

/** One row of the chat list: an item on its own, or steps that came one after another, shown as one card. */
sealed interface TimelineRow {
    /** The key of the item it shows, or of a group's first step behind [STEPS_KEY]. Scrolling to an item uses it. */
    val key: String

    /**
     * What the chat list keys the row by. Item keys are only unique within one item type, since ids are opaque and a
     * message and a step could share one, and the list crashes on two rows with one key. So it names the type too.
     */
    val listKey: String

    data class Single(
        val item: TimelineItem,
    ) : TimelineRow {
        override val key: String get() = item.key

        override val listKey: String get() = typeTag(item) + item.key
    }

    /** Two or more tool steps in a row. Keyed by the first, so the group keeps its state as steps join it. */
    data class Steps(
        val tools: List<TimelineItem.Tool>,
    ) : TimelineRow {
        override val key: String get() = STEPS_KEY + tools.first().key

        override val listKey: String get() = key

        /** True when this group holds the item [key]. */
        fun holds(key: String): Boolean = tools.any { it.key == key }
    }

    companion object {
        const val STEPS_KEY = "steps:"

        // Each ends in a character STEPS_KEY does not, so a typed key never equals a group's key.
        private fun typeTag(item: TimelineItem): String =
            when (item) {
                is TimelineItem.Message -> "message|"
                is TimelineItem.Tool -> "tool|"
                is TimelineItem.Notice -> "notice|"
                is TimelineItem.PortOpened -> "port|"
                is TimelineItem.EarlierConversation -> "earlier|"
                is TimelineItem.EarlierNewer -> "newer|"
            }
    }
}

/**
 * [items] as chat rows: steps that follow one another become one [TimelineRow.Steps], so a run of commands does not
 * push the conversation off the screen. A step that waits for your approval always stands alone, where you see it.
 */
internal fun groupSteps(items: List<TimelineItem>): List<TimelineRow> {
    val rows = mutableListOf<TimelineRow>()
    val run = mutableListOf<TimelineItem.Tool>()

    fun endRun() {
        when (run.size) {
            0 -> Unit
            1 -> rows += TimelineRow.Single(run.single())
            else -> rows += TimelineRow.Steps(run.toList())
        }
        run.clear()
    }
    for (item in items) {
        if (item is TimelineItem.Tool && item.approval == null) {
            run += item
        } else {
            endRun()
            rows += TimelineRow.Single(item)
        }
    }
    endRun()
    return rows
}

/** What the chat list reuses a row's layout by: the item's type for one item, and none of those for a group. */
internal val TimelineRow.contentType: Any?
    get() = (this as? TimelineRow.Single)?.item?.let { it::class }

/** True when this row shows [key]: the item itself, a step in a group, or the step an approval belongs to. */
internal fun TimelineRow.shows(key: String): Boolean =
    when (this) {
        is TimelineRow.Steps -> holds(key)
        is TimelineRow.Single -> item.key == key || (item as? TimelineItem.Tool)?.approval?.toolCallId == key
    }

/** What a collapsed group of steps says: how many, the latest, and whether any still runs or failed. */
internal data class StepsSummary(
    val count: Int,
    val latest: TimelineItem.Tool,
    val running: Boolean,
    val failed: Int,
)

internal fun stepsSummary(tools: List<TimelineItem.Tool>): StepsSummary =
    StepsSummary(
        count = tools.size,
        latest = tools.last(),
        running = tools.any { it.status == ToolCallStatus.IN_PROGRESS || it.status == ToolCallStatus.PENDING },
        failed = tools.count { it.status == ToolCallStatus.FAILED },
    )
