package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ToolCallStatus
import java.util.IdentityHashMap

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
 *
 * A row of [previous] that shows the very same items is used again, so a row whose items did not change is the same
 * object as before, and the chat can skip drawing it again.
 */
internal fun groupSteps(
    items: List<TimelineItem>,
    previous: List<TimelineRow> = emptyList(),
): List<TimelineRow> {
    val rows = ArrayList<TimelineRow>()
    val reuse = RowReuse(previous)
    val run = mutableListOf<TimelineItem.Tool>()

    fun endRun() {
        when (run.size) {
            0 -> Unit
            1 -> rows += reuse.single(run.single())
            else -> rows += reuse.steps(run)
        }
        run.clear()
    }
    for (item in items) {
        if (item is TimelineItem.Tool && item.approval == null) {
            run += item
        } else {
            endRun()
            rows += reuse.single(item)
        }
    }
    endRun()
    return rows
}

/**
 * Finds the rows of the last build that can be used again. Builds come in order, and between two of them usually only
 * the last row changed, so it walks [previous] alongside the new rows. A row whose first item has the same type and
 * key, but is a new object, was replaced in place. Anything else, such as an earlier window that moved, falls back to
 * a lookup by first item, made once.
 */
private class RowReuse(
    private val previous: List<TimelineRow>,
) {
    private var next = 0
    private var byFirst: IdentityHashMap<TimelineItem, TimelineRow>? = null

    fun single(item: TimelineItem): TimelineRow = (find(item) as? TimelineRow.Single) ?: TimelineRow.Single(item)

    fun steps(run: List<TimelineItem.Tool>): TimelineRow =
        (find(run.first()) as? TimelineRow.Steps)?.takeIf { it.tools.sameItems(run) }
            ?: TimelineRow.Steps(run.toList())

    private fun find(first: TimelineItem): TimelineRow? {
        val map = byFirst
        val row = previous.getOrNull(next)
        return when {
            map != null -> map[first]
            row == null -> null
            row.first === first -> row.also { next++ }
            row.first.javaClass == first.javaClass && row.first.key == first.key -> null.also { next++ }
            else -> lookUp()[first]
        }
    }

    private fun lookUp(): IdentityHashMap<TimelineItem, TimelineRow> =
        IdentityHashMap<TimelineItem, TimelineRow>(previous.size - next).also { map ->
            for (index in next until previous.size) map[previous[index].first] = previous[index]
            byFirst = map
        }

    private val TimelineRow.first: TimelineItem
        get() =
            when (this) {
                is TimelineRow.Single -> item
                is TimelineRow.Steps -> tools.first()
            }

    private fun List<TimelineItem.Tool>.sameItems(other: List<TimelineItem.Tool>): Boolean =
        size == other.size && indices.all { this[it] === other[it] }
}

/** True when this row is the card of the step that carries approval [approvalId]. */
internal fun TimelineRow.carries(approvalId: String): Boolean =
    ((this as? TimelineRow.Single)?.item as? TimelineItem.Tool)?.approval?.id == approvalId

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
