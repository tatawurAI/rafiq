package ai.tatawur.rafiq.client

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList

/**
 * One thread's timeline as the reducer keeps it: a persistent list with an index from each item's type and key to
 * its place. An event adds or replaces an item in about constant time and shares the rest with the state before it,
 * so folding a long history is not quadratic in its length (ADR 0023). To everything else it is a plain read-only
 * list, and it equals any list with the same items.
 *
 * Its items are in `seq` order. Events are reduced in order and an item is added at the end, a change keeps the item's
 * place and its `seq`, and a merge sorts by `seq`. The chat relies on that to find a conversation start by binary
 * search, so a new way to build a timeline must keep it.
 *
 * Each type and key is meant to be in a timeline once, as the reducer keeps it. Should two items share one, the index
 * finds the first, and changing either keeps both in the list.
 */
internal class Timeline private constructor(
    private val items: PersistentList<TimelineItem>,
    private val places: PersistentMap<Slot, Int>,
) : AbstractList<TimelineItem>() {
    override val size: Int get() = items.size

    override fun get(index: Int): TimelineItem = items[index]

    /**
     * True when no two items share a type and key. The index holds one place per type and key that is in the list,
     * so it has as many as the list has items only then.
     */
    val distinctSlots: Boolean get() = places.size == items.size

    // From the end, where an event changes a timeline: the state after an event and the one before it differ in the
    // last items, so the flows that skip an equal state tell them apart at once, not after a walk of the whole chat.
    override fun equals(other: Any?): Boolean {
        if (other === this) return true
        if (other !is Timeline) return super.equals(other)
        if (other.size != size) return false
        for (i in size - 1 downTo 0) if (items[i] != other.items[i]) return false
        return true
    }

    override fun hashCode(): Int = super.hashCode()

    /** Where the item of type [T] with [key] is, or -1. Keys are only unique within one item type. */
    inline fun <reified T : TimelineItem> indexOfKey(key: String): Int = placeOf(T::class.java, key)

    fun placeOf(
        type: Class<out TimelineItem>,
        key: String,
    ): Int = places[Slot(type, key)] ?: -1

    /** This timeline with [item] at the end. */
    fun add(item: TimelineItem): Timeline {
        val slot = Slot.of(item)
        return Timeline(items.add(item), if (slot in places) places else places.put(slot, items.size))
    }

    /** This timeline with [item] at [index], or this same timeline when it already holds an equal item there. */
    fun set(
        index: Int,
        item: TimelineItem,
    ): Timeline {
        val old = items[index]
        if (old == item) return this
        val oldSlot = Slot.of(old)
        val newSlot = Slot.of(item)
        // Only this item's own entry goes: another item with the same slot keeps being found.
        val moved = if (oldSlot == newSlot || places[oldSlot] != index) places else places.remove(oldSlot)
        val placed = if (moved[newSlot]?.let { it < index } == true) moved else moved.put(newSlot, index)
        return Timeline(items.set(index, item), placed)
    }

    /** This timeline with [change] applied to each item, or this same timeline when it changed none. */
    fun mapItems(change: (TimelineItem) -> TimelineItem): Timeline {
        var next = this
        items.forEachIndexed { index, item -> next = next.set(index, change(item)) }
        return next
    }

    /** This timeline without the items [drop] matches, or this same timeline when it matches none. */
    fun removeItems(drop: (TimelineItem) -> Boolean): Timeline =
        if (items.none(drop)) this else of(items.filterNot(drop))

    /** The type and key an item is found by. */
    data class Slot(
        val type: Class<out TimelineItem>,
        val key: String,
    ) {
        companion object {
            fun of(item: TimelineItem) = Slot(item.javaClass, item.key)
        }
    }

    companion object {
        val EMPTY = Timeline(persistentListOf(), persistentHashMapOf())

        /** [list] as a [Timeline], without a copy when it is one already. */
        fun of(list: List<TimelineItem>): Timeline =
            list as? Timeline
                ?: Timeline(
                    list.toPersistentList(),
                    // Should two items share a slot, the first one is found, as a search from the start would.
                    list.withIndex().reversed().fold(persistentHashMapOf()) { places, (index, item) ->
                        places.put(Slot.of(item), index)
                    },
                )
    }
}
