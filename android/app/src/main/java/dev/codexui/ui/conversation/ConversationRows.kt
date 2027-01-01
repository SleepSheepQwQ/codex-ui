package dev.codexui.ui.conversation

import dev.codexui.domain.StreamItem
import dev.codexui.ui.settings.Element

internal val StreamItem.activityElement: Element?
    get() = when (type) {
        "reasoning" -> Element.REASONING
        "commandExecution" -> Element.COMMAND
        "fileChange" -> Element.FILES
        "plan" -> Element.PLAN
        "webSearch", "mcpToolCall", "dynamicToolCall", "collabToolCall", "collabAgentToolCall", "subAgentActivity", "imageView" -> Element.TOOLS
        else -> null
    }

internal val StreamItem.activityLabel: String
    get() = when (type) {
        "webSearch" -> "网页搜索"
        "imageView" -> "查看图片"
        "collabAgentToolCall" -> "子代理协作"
        "subAgentActivity" -> "子代理活动"
        else -> activityElement?.takeUnless { it == Element.TOOLS }?.label ?: "工具调用"
    }

internal enum class ActivityStatus(val label: String, val problem: Boolean = false) {
    FAILED("失败", true), DECLINED("已拒绝", true), INTERRUPTED("已中断", true), CANCELLED("已取消", true),
    RUNNING("进行中"), COMPLETED("已完成"), ENDED("已结束"),
}

// An active history snapshot may already contain terminal tool results.
// Conversely, sealing a turn ends unfinished steps without proving success.
internal val StreamItem.activityStatus: ActivityStatus?
    get() = when (status?.lowercase()) {
        "failed", "error" -> ActivityStatus.FAILED
        "declined" -> ActivityStatus.DECLINED
        "interrupted" -> ActivityStatus.INTERRUPTED
        "cancelled", "canceled" -> ActivityStatus.CANCELLED
        "completed" -> ActivityStatus.COMPLETED
        "inprogress", null -> if (completed) ActivityStatus.ENDED else ActivityStatus.RUNNING
        else -> null
    }

// Count the current (turn, item) snapshots, not notifications. A correction
// replaces the previous result even if it splits or rejoins a color segment.
private fun List<StreamItem>.statusCounts(includeAll: Boolean): String? {
    val counts = IntArray(ActivityStatus.entries.size)
    for (item in this) {
        val status = item.activityStatus ?: continue
        if (includeAll || status.problem || status == ActivityStatus.RUNNING) counts[status.ordinal]++
    }
    return buildString {
        for (status in ActivityStatus.entries) {
            val count = counts[status.ordinal]
            if (count == 0) continue
            if (includeAll && count == this@statusCounts.size) return status.label
            if (isNotEmpty()) append(" · ")
            append(count).append(" 项").append(status.label)
        }
    }.ifEmpty { null }
}

internal data class ConversationRow(
    val message: StreamItem?,
    val activity: List<StreamItem> = emptyList(),
) {
    val key get() = message?.key ?: "activity:${activity.first().key}"
    val summary get() = activity.groupingBy { it.activityLabel }.eachCount().entries
        .joinToString(" · ") { (label, count) -> if (count == 1) label else "$label ×$count" }
    val activityNotice get() = activity.statusCounts(includeAll = false)
}

internal data class ActivitySegment(
    val label: String,
    val items: List<StreamItem>,
    val failed: Boolean,
) {
    val count get() = items.size
    val text: String get() = if (count == 1) label else "$label ×$count"
    val description: String
        get() {
            val results = if (count == 1) items.first().activityStatus?.label ?: items.first().status
                else items.statusCounts(includeAll = true)
            return if (results == null) text else "$text · $results"
        }
    val expandable get() = items.any { it.type != "reasoning" && (it.text.isNotBlank() || it.output.isNotEmpty()) }
}

// Positions change whenever a newer step arrives. Track explicit choices by
// turn-scoped item keys, including every member in case a result splits the run.
internal data class ActivityExpansion(
    val defaultOpen: Boolean = false,
    private val exceptions: Set<String> = emptySet(),
) {
    private fun overridden(segment: ActivitySegment) =
        exceptions.isNotEmpty() && segment.items.any { it.key in exceptions }

    fun shows(segment: ActivitySegment) = defaultOpen != overridden(segment)

    fun toggle(segment: ActivitySegment): ActivityExpansion {
        if (!segment.expandable) return this
        val keys = segment.items.map { it.key }
        return copy(exceptions = if (overridden(segment)) exceptions - keys.toSet() else exceptions + keys)
    }

    companion object {
        val Closed = ActivityExpansion()
        val All = ActivityExpansion(defaultOpen = true)
    }
}

private val StreamItem.activityFailed: Boolean
    get() = activityStatus?.problem == true

/**
 * Compress adjacent activity items without losing their execution order.
 *
 * A later success/failure transition deliberately starts a new segment, so a
 * strip can show blue/red/blue instead of collapsing the entire category into
 * one misleading color.
 */
internal fun activitySegments(activity: List<StreamItem>): List<ActivitySegment> = buildList {
    var start = 0
    while (start < activity.size) {
        val label = activity[start].activityLabel
        val failed = activity[start].activityFailed
        var end = start + 1
        while (end < activity.size && activity[end].activityLabel == label &&
            activity[end].activityFailed == failed) end++
        add(ActivitySegment(label, activity.subList(start, end), failed))
        start = end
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
