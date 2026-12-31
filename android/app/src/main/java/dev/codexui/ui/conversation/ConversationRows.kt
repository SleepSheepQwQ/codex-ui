package dev.codexui.ui.conversation

import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.OutputRevision
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.outputRevision
import dev.codexui.ui.settings.Element
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf

internal val StreamItem.activityElement: Element?
    get() = when (type) {
        "reasoning" -> Element.REASONING
        "commandExecution" -> Element.COMMAND
        "fileChange" -> Element.FILES
        "plan" -> Element.PLAN
        "webSearch", "mcpToolCall", "dynamicToolCall", "collabToolCall", "imageView" -> Element.TOOLS
        else -> null
    }

internal val StreamItem.activityLabel: String
    get() = when (type) {
        "webSearch" -> "网页搜索"
        "imageView" -> "查看图片"
        else -> activityElement?.takeUnless { it == Element.TOOLS }?.label ?: "工具调用"
    }

internal enum class ActivityStatus(val label: String) {
    RUNNING("进行中"), COMPLETED("已完成"), FAILED("失败"), DECLINED("已拒绝"),
    INTERRUPTED("已中断"), ENDED("已结束"),
}

// A restored active turn can already contain finished commands. Conversely,
// closing a turn seals unfinished items without implying they succeeded.
internal val StreamItem.activityStatus: ActivityStatus?
    get() = when (status) {
        "completed" -> ActivityStatus.COMPLETED
        "failed" -> ActivityStatus.FAILED
        "declined" -> ActivityStatus.DECLINED
        "interrupted" -> ActivityStatus.INTERRUPTED
        "inProgress", null -> if (completed) ActivityStatus.ENDED else ActivityStatus.RUNNING
        else -> null
    }

internal data class ActivitySummary(
    val categories: String,
    val failures: Int,
    val declined: Int,
    val interrupted: Int,
    val running: Boolean,
    val turn: String?,
)

internal data class ConversationRow(
    val message: StreamItem?,
    val activity: List<StreamItem> = emptyList(),
) {
    val key get() = message?.key ?: "activity:${activity.first().key}"

    fun summary(outcome: String? = null): ActivitySummary {
        // The reducer keys these snapshots by (turn, item). Count the current
        // items, never notifications, so later corrections replace old results.
        val categories = linkedMapOf<String, Int>()
        var failures = 0
        var declined = 0
        var interrupted = 0
        var running = false
        for (item in activity) {
            val label = item.activityLabel
            categories[label] = (categories[label] ?: 0) + 1
            when (item.activityStatus) {
                ActivityStatus.FAILED -> failures++
                ActivityStatus.DECLINED -> declined++
                ActivityStatus.INTERRUPTED -> interrupted++
                ActivityStatus.RUNNING -> running = true
                else -> Unit
            }
        }
        return ActivitySummary(
            categories.entries.joinToString(" · ") { (label, n) -> if (n == 1) label else "$label ×$n" },
            failures, declined, interrupted, running,
            when (outcome) {
                "failed" -> "回合失败"
                "interrupted" -> "回合已中断"
                else -> null
            },
        )
    }
}

// Cache only membership and list metadata. Resolve current text, output and
// statuses inside the lazy item, even if several updates skipped a UI frame.
internal class ConversationRowKeys(row: ConversationRow) {
    val message = row.message?.key
    val activity = if (row.activity.isEmpty()) emptyList() else row.activity.map { it.key }
    val key = message ?: row.key
    val contentType = row.message?.type ?: "activity"

    fun resolve(items: Map<String, StreamItem>) = ConversationRow(
        message?.let { items.getValue(it) },
        if (activity.isEmpty()) emptyList() else activity.map { items.getValue(it) },
    )
}

// A lazy slot owns this cache, not the history. A delta in a different turn
// must not allocate a new tool list or invalidate an unchanged strip's actions.
internal class VisibleStrip(private val keys: ConversationRowKeys) {
    private var last: ConversationRow? = null

    fun resolve(items: Map<String, StreamItem>): ConversationRow {
        val old = last
        if (old != null && old.message === keys.message?.let { items.getValue(it) } &&
            keys.activity.indices.all { old.activity[it] === items.getValue(keys.activity[it]) }
        ) return old
        return keys.resolve(items).also { last = it }
    }
}

// No text in the lazy index: corrected outputs of equal length still resolve
// from the newest snapshot. Prefixes cannot collide with numeric StreamItem keys.
internal sealed interface ChatEntry {
    val key: String
    val contentType: String

    class Body(val row: ConversationRowKeys) : ChatEntry {
        override val key = row.key
        override val contentType = row.contentType
    }

    class Strip(val row: ConversationRowKeys) : ChatEntry {
        override val key = "strip:${row.activity.first()}"
        override val contentType = "strip"
    }

    class Tool(val id: String) : ChatEntry {
        override val key = "tool:$id"
        override val contentType = "tool"
    }

    class Output(val id: String, val range: IntRange) : ChatEntry {
        override val key = "output:${range.first}:$id"
        override val contentType = "output"
    }
}

// In reverse layout, newly revealed rows precede the button. A concurrent
// delta or error banner can shift its predicted position before composition.
internal class ToggleAnchor(private val key: String, private val predicted: Int, private val reveal: Int) {
    fun resolve(snapshot: VisibleOutputs.Snapshot, leading: Int): Int? {
        val guess = predicted - leading
        val index = if (snapshot.entries.getOrNull(guess)?.key == key) guess else snapshot.positions.buttonIndex(key)
        if (index < 0) return null
        return leading + (index - reveal).coerceAtLeast(0)
    }
}

internal const val OUTPUT_WIDTH = 384
internal const val OUTPUT_LINES = 8

internal fun cutsPair(last: Char, next: Char) =
    last.isHighSurrogate() || (last == '\r' && next == '\n')

internal fun outputRanges(text: String): List<IntRange> = splitOutput(StreamText.of(text))

private fun splitOutput(
    text: StreamText,
    previous: PersistentList<IntRange> = persistentListOf(),
    append: Boolean = false,
    onScan: ((Int) -> Unit)? = null,
): PersistentList<IntRange> {
    // Even a full final block can end in half a pair. On a verified append
    // only this block and the new suffix need scanning.
    var index = if (append && previous.isNotEmpty()) previous.lastIndex else 0
    var start = previous.getOrNull(index)?.first ?: 0
    val ranges = previous.builder()
    fun emit(end: Int) {
        if (index == ranges.size) ranges.add(start until end)
        else if (ranges[index].first != start || ranges[index].last != end - 1) {
            ranges[index] = start until end
        }
        index++
        start = end
    }
    // Delay a boundary until the next character, including across storage
    // blocks. Keep CRLF and surrogate pairs together at the 384-unit limit.
    var position = start
    var lines = 0
    var last = '\u0000'
    onScan?.invoke(text.length - start)
    text.forEachChunk(start, text.length) { block, from, limit ->
        for (i in from until limit) {
            val c = block[i]
            if (position - start == OUTPUT_WIDTH || lines == OUTPUT_LINES) {
                emit(if (cutsPair(last, c)) position - 1 else position)
                lines = 0
            }
            if (c == '\n') lines++
            last = c
            position++
        }
    }
    if (start < position) emit(position)
    // Shrinking from a newline-heavy snapshot must not shift the tail for
    // each removed range.
    while (ranges.size > index) ranges.removeAt(ranges.lastIndex)
    return ranges.build()
}

// Local to a single chat or preview. The click and the following layout share
// the same split. A snapshot correction or a rolling, truncated tail is not
// necessarily an append, even when it has exactly the expected length.
internal class OutputIndex(private val onScan: ((Int) -> Unit)? = null) {
    private class Split(
        val text: StreamText,
        val ranges: List<IntRange>,
        val rolling: RollingOutput? = null,
    )
    private val splits = mutableMapOf<String, Split>()
    private var scratch: RollingOutput.Scratch? = null
    private var retained: Set<String>? = null

    // Inspect the live index without flattening text or retaining its snapshots.
    // Counts primitive array capacity, not a heap estimate.
    data class Storage(val blocks: Int, val lineBytes: Int, val rangeBytes: Int, val scratchBytes: Int) {
        val arrayBytes get() = lineBytes + rangeBytes + scratchBytes
    }

    fun rollingStorage() = Storage(
        splits.values.sumOf { it.rolling?.blockCount ?: 0 },
        splits.values.sumOf { it.rolling?.lineBytes ?: 0 },
        splits.values.sumOf { it.rolling?.rangeBytes(it.ranges) ?: 0 },
        scratch?.bytes ?: 0,
    )

    fun ranges(id: String, text: StreamText): List<IntRange> {
        val old = splits[id]
        if (old == null) return splitOutput(text, onScan = onScan).also {
            retained = null // A click can prepare a split before the layout commits.
            splits[id] = Split(text, it)
        }
        val append = text.startsWith(old.text)
        if (append && text.length == old.text.length) return old.ranges
        // Cutting through a surrogate pair leaves the window one unit short.
        // Length selects the algorithm, never proves that text is unchanged.
        if ((!append || old.rolling != null) &&
            text.length in (MAX_TOOL_OUTPUT - 1)..Short.MAX_VALUE.toInt() && old.text.length >= MAX_TOOL_OUTPUT - 1
        ) {
            val rolling = old.rolling ?: RollingOutput()
            val buffers = scratch ?: RollingOutput.Scratch().also { scratch = it }
            return rolling.split(text, old.ranges, buffers, onScan).also { splits[id] = Split(text, it, rolling) }
        }
        val previous = old.ranges as? PersistentList<IntRange> ?: persistentListOf()
        return splitOutput(text, previous, append, onScan).also { splits[id] = Split(text, it) }
    }

    fun retain(open: Set<String>) {
        if (retained === open) return
        splits.keys.retainAll(open)
        if (scratch != null && splits.values.none { it.rolling != null }) scratch = null
        retained = open
    }
}

// One instance per layout and expansion selection. A folded strip remembers
// open logs in the viewport, but they must not participate in indexing.
internal class VisibleOutputs(
    private val layout: ChatLayout,
    open: Set<String>,
    private val split: (String, StreamText) -> List<IntRange>,
) {
    // Bind one immutable list to one set of ranges. Reusing a snapshot does
    // not require Compose to compare a map of every open log on each delta.
    class Snapshot(
        val ranges: PersistentMap<String, List<IntRange>>,
        val positions: ChatLayout.Positions,
    ) {
        val entries = positions.entries(ranges)
    }

    val ids: Set<String> = open.filterTo(mutableSetOf()) { layout.showsTool(it) }
    // Reuse only the lookup buffer. No snapshot or lazy entry captures it.
    private val scratch = if (ids.size > 1) hashSetOf<String>() else null
    private var previous: OutputRevision? = null
    private var cached: Snapshot? = null

    fun resolve(items: Map<String, StreamItem>): Snapshot {
        val prior = cached
        val current = items.outputRevision
        val last = previous
        if (prior != null && (ids.isEmpty() || (current != null && current === last))) return prior
        val ranges = prior?.ranges ?: persistentMapOf<String, List<IntRange>>()
        var positions = prior?.positions
        val next = if (current != null && last != null && current.onlyThisLogChangedSince(last)) {
            val id = current.key
            if (id !in ids) ranges else {
                val blocks = split(id, items.getValue(id).log)
                val old = ranges[id]
                if (old?.size != blocks.size) positions = null
                if (old === blocks) ranges else ranges.put(id, blocks)
            }
        } else {
            // A single lookup is cheaper than tracing multiple changes.
            val toCheck = if (current != null && last != null && scratch != null)
                current.logsToCheckSince(last, ids, scratch) else ids
            var updated: PersistentMap.Builder<String, List<IntRange>>? = null
            for (id in toCheck) {
                val log = items[id]?.log
                val blocks = log?.let { split(id, it) }
                val old = ranges[id]
                if (old === blocks) continue
                // Two opposite changes can cancel in the total.
                if (old?.size != blocks?.size) positions = null
                val builder = updated ?: ranges.builder().also { updated = it }
                if (blocks == null) builder.remove(id) else builder[id] = blocks
            }
            updated?.build() ?: ranges
        }
        previous = current
        if (prior != null && next === ranges) return prior
        return Snapshot(next, positions ?: layout.Positions(next)).also { cached = it }
    }
}

// Rebuild the message/tool skeleton only when grouping or strip expansion
// changes. Each open output adds one run, not a key and object for every
// offscreen block. Indices run backwards in the chat's reversed LazyColumn.
internal class ChatLayout(rows: List<ConversationRowKeys>, expanded: Map<String, Boolean>) {
    private val base = mutableListOf<ChatEntry>()
    private val tools = linkedMapOf<String, Int>()

    init {
        for (row in rows) {
            val first = row.activity.firstOrNull()
            if (first != null) {
                if (expanded[first] == true) {
                    for (id in row.activity.asReversed()) {
                        tools[id] = base.size
                        base.add(ChatEntry.Tool(id))
                    }
                }
                base.add(ChatEntry.Strip(row))
            }
            if (row.message != null) base.add(ChatEntry.Body(row))
        }
    }

    fun showsTool(id: String) = id in tools

    private class Run(val id: String, val start: Int, val count: Int, val cumulative: Int)

    // The positions depend only on block counts. Each returned lazy list
    // binds its own immutable ranges, including same-count boundary changes.
    inner class Positions(outputs: Map<String, List<IntRange>>) {
        private val runs = mutableListOf<Run>()

        init {
            var added = 0
            if (outputs.isNotEmpty()) for ((id, position) in tools) {
                val count = outputs[id]?.size ?: continue
                if (count == 0) continue
                val start = position + added
                added += count
                runs.add(Run(id, start, count, added))
            }
        }

        // A displaced toggle belongs to the skeleton. Skip whole runs instead
        // of constructing every offscreen Output on the way to its button.
        fun buttonIndex(key: String): Int {
            var index = base.indexOfFirst { it.key == key }
            if (index < 0) return -1
            for (run in runs) {
                if (run.start > index) break
                index += run.count
            }
            return index
        }

        fun entries(ranges: Map<String, List<IntRange>>): List<ChatEntry> {
            if (runs.isEmpty()) return base
            return object : AbstractList<ChatEntry>() {
                override val size = base.size + runs.last().cumulative

                override fun get(index: Int): ChatEntry {
                    val found = runs.binarySearchBy(index) { it.start }
                    val preceding = if (found >= 0) found else -found - 2
                    if (preceding < 0) return base[index]
                    val run = runs[preceding]
                    val offset = index - run.start
                    return if (offset < run.count) {
                        ChatEntry.Output(run.id, ranges.getValue(run.id)[run.count - 1 - offset])
                    } else base[index - run.cumulative]
                }
            }
        }
    }

    fun entries(outputs: Map<String, List<IntRange>>): List<ChatEntry> = Positions(outputs).entries(outputs)
}

// Preserve every message as an independently keyed lazy item. Only process
// events move: collect them under the last reply in this part of the turn.
internal fun conversationRows(items: Collection<StreamItem>): List<ConversationRow> = buildList {
    var turn: String? = null
    var reply = -1
    var pending = mutableListOf<StreamItem>()
    fun flush() {
        if (pending.isNotEmpty()) {
            if (reply >= 0) this[reply] = this[reply].copy(activity = pending)
            else add(ConversationRow(null, pending))
            pending = mutableListOf()
        }
        reply = -1
    }
    for (item in items) {
        if (turn != item.turnId) flush()
        turn = item.turnId
        when {
            item.activityElement != null -> pending.add(item)
            item.type == "agentMessage" -> if (!item.body.isBlank()) {
                reply = size
                add(ConversationRow(item))
            }
            else -> {
                // Includes user steering in the middle of a running turn.
                flush()
                add(ConversationRow(item))
            }
        }
    }
    flush()
}
