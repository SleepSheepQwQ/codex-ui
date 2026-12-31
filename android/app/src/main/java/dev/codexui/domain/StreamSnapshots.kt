package dev.codexui.domain

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap

private const val LOG_RUNS_PER_BLOCK = 16

// Keep two short blocks of log changes, never parent snapshots or log text.
// Consecutive writes share a run. Crossing a block boundary drops the older
// block in O(1) without mutating the history of a sibling snapshot.
internal class OutputRevision(val key: String, previous: OutputRevision?) {
    private class Run(val key: String, val before: Any, val prior: Run?) {
        val size: Int = (prior?.size ?: 0) + 1

        // Sibling runs may start at the same token. They can only share
        // unchanged outputs when they also edited the same key.
        fun reaches(other: OutputRevision): Boolean =
            before === other.token || (key == other.key && before === other.head.before)
    }

    private val token = Any()
    private val head: Run
    private val older: Run?

    init {
        when {
            previous == null -> {
                head = Run(key, Any(), null)
                older = null
            }
            previous.key == key -> {
                head = previous.head
                older = previous.older
            }
            previous.head.size == LOG_RUNS_PER_BLOCK -> {
                head = Run(key, previous.token, null)
                older = previous.head
            }
            else -> {
                head = Run(key, previous.token, previous.head)
                older = previous.older
            }
        }
    }

    fun onlyThisLogChangedSince(other: OutputRevision) = head.reaches(other)

    // The result borrows scratch for this read only. If the origin is missing
    // (restore, divergent branch, long gap), never return a partial change set.
    fun logsToCheckSince(
        other: OutputRevision,
        watched: Set<String>,
        scratch: MutableSet<String>,
    ): Set<String> {
        scratch.clear()
        fun collect(block: Run?): Boolean {
            var run = block
            while (run != null) {
                // A reader may have stopped midway through this run, so
                // include its key before checking the origin.
                if (run.key in watched) scratch.add(run.key)
                if (scratch.size == watched.size || run.reaches(other)) return true
                run = run.prior
            }
            return false
        }
        return if (collect(head) || collect(older)) scratch else watched
    }
}

// Preserve insertion order, including corrections to an earlier item. The
// grouping token never points at an old snapshot (or any of its log text).
private class StreamItems(
    val data: PersistentMap<String, StreamItem>,
    val grouping: Any,
    val changedKey: String,
    val outputs: OutputRevision,
) : Map<String, StreamItem> by data {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        // A StateFlow comparison of two successive snapshots should not walk
        // the entire history just to find a change near the end.
        if (other is StreamItems && data[other.changedKey] != other[other.changedKey]) return false
        return data == other
    }

    override fun hashCode() = data.hashCode()
    override fun toString() = data.toString()
}

internal val Map<String, StreamItem>.groupingKey: Any
    get() = (this as? StreamItems)?.grouping ?: this

internal val Map<String, StreamItem>.outputRevision: OutputRevision?
    get() = (this as? StreamItems)?.outputs

internal fun Map<String, StreamItem>.withItem(
    item: StreamItem,
    key: String = item.key,
    old: StreamItem? = this[key],
): Map<String, StreamItem> {
    if (old == item) return this
    val snapshot = this as? StreamItems
    // A blank reply is absent from the list. Its first nonblank delta moves
    // the pending tools under that reply, even though its ID did not change.
    val sameGroup = old != null && old.type == item.type &&
        (item.type != "agentMessage" || old.body.isBlank() == item.body.isBlank())
    val grouping = if (sameGroup && snapshot != null) snapshot.grouping else Any()
    val outputs = if (snapshot != null && old?.log === item.log) snapshot.outputs
        else OutputRevision(key, if (sameGroup) snapshot?.outputs else null)
    return StreamItems((snapshot?.data ?: toPersistentMap()).put(key, item), grouping, key, outputs)
}

private const val MAX_EVENTS = 500

// A ring of persistent slots keeps previous reducer states readable after
// wraparound. Expose only the chronological list, not physical slot order.
private class EventWindow(
    private val slots: PersistentList<CodexEvent>,
    private val first: Int = 0,
) : AbstractList<CodexEvent>() {
    override val size get() = slots.size

    override fun get(index: Int): CodexEvent {
        if (index !in indices) throw IndexOutOfBoundsException("index=$index, size=$size")
        return slots[(first + index) % MAX_EVENTS]
    }

    fun append(event: CodexEvent): EventWindow =
        if (size < MAX_EVENTS) EventWindow(slots.add(event))
        else EventWindow(slots.set(first, event), (first + 1) % MAX_EVENTS)
}

internal fun List<CodexEvent>.withEvent(event: CodexEvent): List<CodexEvent> {
    val window = this as? EventWindow ?: EventWindow(takeLast(MAX_EVENTS).toPersistentList())
    return window.append(event)
}
