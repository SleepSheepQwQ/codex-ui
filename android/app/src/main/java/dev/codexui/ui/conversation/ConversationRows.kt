package dev.codexui.ui.conversation

import dev.codexui.domain.StreamItem
import dev.codexui.ui.settings.Element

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
    val key = row.key
    val contentType = row.message?.type ?: "activity"
    val message = row.message?.key
    val activity = row.activity.map { it.key }

    fun resolve(items: Map<String, StreamItem>) = ConversationRow(
        message?.let { items.getValue(it) },
        if (activity.isEmpty()) emptyList() else activity.map { items.getValue(it) },
    )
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

internal fun outputRanges(text: String): List<IntRange> = buildList {
    var start = 0
    while (start < text.length) {
        var end = start
        var lines = 0
        while (end < text.length && end - start < 384 && lines < 8) {
            if (text[end++] == '\n') lines++
        }
        if (end < text.length && (text[end - 1].isHighSurrogate() ||
                (text[end - 1] == '\r' && text[end] == '\n'))) end--
        add(start until end)
        start = end
    }
}

// Same reverse order as the chat's LazyColumn. Keep the strip keyed to the
// first activity when an incoming reply takes over an activity-only row.
internal fun chatEntries(
    rows: List<ConversationRowKeys>,
    expanded: Map<String, Boolean>,
    outputs: Map<String, List<IntRange>>,
): List<ChatEntry> = buildList {
    for (row in rows) {
        val first = row.activity.firstOrNull()
        if (first != null) {
            if (expanded[first] == true) {
                for (id in row.activity.asReversed()) {
                    for (range in outputs[id].orEmpty().asReversed()) add(ChatEntry.Output(id, range))
                    add(ChatEntry.Tool(id))
                }
            }
            add(ChatEntry.Strip(row))
        }
        if (row.message != null) add(ChatEntry.Body(row))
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
            item.type == "agentMessage" -> if (item.text.isNotBlank()) {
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
