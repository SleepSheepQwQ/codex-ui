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

internal data class ConversationRow(
    val message: StreamItem?,
    val activity: List<StreamItem> = emptyList(),
) {
    val key get() = message?.key ?: "activity:${activity.first().key}"
    val summary get() = activity.groupingBy { it.activityLabel }.eachCount().entries
        .joinToString(" · ") { (label, count) -> if (count == 1) label else "$label ×$count" }
}

internal data class ActivitySegment(
    val label: String,
    val items: List<StreamItem>,
    val failed: Boolean,
) {
    val count get() = items.size
    val text: String get() = if (count == 1) label else "$label ×$count"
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

private val failedActivityStatuses = setOf(
    "failed", "declined", "interrupted", "cancelled", "canceled", "error",
)

internal val StreamItem.activityFailed: Boolean
    get() = status?.lowercase()?.let(failedActivityStatuses::contains) == true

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
