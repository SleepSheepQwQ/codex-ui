package dev.codexui.ui.conversation

import dev.codexui.domain.OutputRevision
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.outputRevision
import dev.codexui.ui.settings.Element
import kotlinx.collections.immutable.PersistentList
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
    fun resolve(entries: List<ChatEntry>, leading: Int): Int? {
        val guess = predicted - leading
        val index = if (entries.getOrNull(guess)?.key == key) guess else entries.indexOfFirst { it.key == key }
        if (index < 0) return null
        return leading + (index - reveal).coerceAtLeast(0)
    }
}

internal fun outputRanges(text: String): List<IntRange> = splitOutput(StreamText.of(text))

private fun splitOutput(
    text: StreamText,
    previous: PersistentList<IntRange> = persistentListOf(),
    append: Boolean = false,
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
    text.forEachChunk(start, text.length) { block, from, limit ->
        for (i in from until limit) {
            val c = block[i]
            if (position - start == 384 || lines == 8) {
                val pair = last.isHighSurrogate() || (last == '\r' && c == '\n')
                emit(if (pair) position - 1 else position)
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
internal class OutputIndex {
    private class Split(val text: StreamText, val ranges: PersistentList<IntRange>)
    private val splits = mutableMapOf<String, Split>()
    private var retained: Set<String>? = null

    fun ranges(id: String, text: StreamText): List<IntRange> {
        val old = splits[id]
        if (old == null) return splitOutput(text).also {
            retained = null // A click can prepare a split before the layout commits.
            splits[id] = Split(text, it)
        }
        val append = text.startsWith(old.text)
        if (append && text.length == old.text.length) return old.ranges
        return splitOutput(text, old.ranges, append).also { splits[id] = Split(text, it) }
    }

    fun retain(open: Set<String>) {
        if (retained === open) return
        splits.keys.retainAll(open)
        retained = open
    }
}

// One instance per layout and expansion selection. A folded strip remembers
// open logs in the viewport, but they must not participate in indexing.
internal class VisibleOutputs(
    layout: ChatLayout,
    open: Set<String>,
    private val split: (String, StreamText) -> List<IntRange>,
) {
    val ids: Set<String> = open.filterTo(mutableSetOf()) { layout.showsTool(it) }
    private var previous: OutputRevision? = null
    private var ranges = persistentMapOf<String, List<IntRange>>()

    fun resolve(items: Map<String, StreamItem>): Map<String, List<IntRange>> {
        if (ids.isEmpty()) return emptyMap()
        val current = items.outputRevision
        val last = previous
        if (current != null && current === last) return ranges
        if (current != null && last != null && current.previous === last.token) {
            val id = current.key
            if (id in ids) {
                val blocks = split(id, items.getValue(id).log)
                if (ranges[id] !== blocks) ranges = ranges.put(id, blocks)
            }
        } else {
            // Initial layout, restored maps and skipped updates cannot be
            // inferred from the last changed key. Reconcile every open ID.
            val next = ranges.builder()
            for (id in ids) {
                val log = items[id]?.log
                if (log == null) next.remove(id) else next[id] = split(id, log)
            }
            ranges = next.build()
        }
        previous = current
        return ranges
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

    private class Run(val id: String, val start: Int, val ranges: List<IntRange>, val cumulative: Int)

    fun entries(outputs: Map<String, List<IntRange>>): List<ChatEntry> {
        if (outputs.isEmpty()) return base
        val runs = mutableListOf<Run>()
        var added = 0
        for ((id, position) in tools) {
            val ranges = outputs[id] ?: continue
            if (ranges.isEmpty()) continue
            val start = position + added
            added += ranges.size
            runs.add(Run(id, start, ranges, added))
        }
        if (runs.isEmpty()) return base
        return object : AbstractList<ChatEntry>() {
            override val size = base.size + added

            override fun get(index: Int): ChatEntry {
                val found = runs.binarySearchBy(index) { it.start }
                val preceding = if (found >= 0) found else -found - 2
                if (preceding < 0) return base[index]
                val run = runs[preceding]
                val offset = index - run.start
                return if (offset < run.ranges.size) {
                    ChatEntry.Output(run.id, run.ranges[run.ranges.lastIndex - offset])
                } else base[index - run.cumulative]
            }
        }
    }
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
