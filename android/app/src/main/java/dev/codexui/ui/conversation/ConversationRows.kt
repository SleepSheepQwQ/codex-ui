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
    val count: Int,
    val failed: Boolean,
) {
    val text: String get() = if (count == 1) label else "$label ×$count"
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
internal fun activitySegments(activity: List<StreamItem>): List<ActivitySegment> =
    activity.fold(mutableListOf<ActivitySegment>()) { segments, item ->
        val previous = segments.lastOrNull()
        if (previous != null &&
            previous.label == item.activityLabel &&
            previous.failed == item.activityFailed
        ) {
            segments[segments.lastIndex] = previous.copy(count = previous.count + 1)
        } else {
            segments += ActivitySegment(item.activityLabel, 1, item.activityFailed)
        }
        segments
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
