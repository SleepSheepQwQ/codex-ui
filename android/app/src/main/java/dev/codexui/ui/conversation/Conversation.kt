package dev.codexui.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.groupingKey
import dev.codexui.domain.string
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.currentDisplay
import dev.codexui.ui.settings.touchHeight

// Keep the live chat's reading state while other pages replace it. A preview
// owns a separate instance, even when it shows the currently active thread.
internal class ConversationViewport(val scroll: LazyListState) {
    val expanded = mutableStateMapOf<String, Boolean>()
    val visibleOutputs = mutableStateMapOf<String, Boolean>()
}

@Composable
internal fun rememberConversationViewport(state: ConversationState) = key(state.endpoint, state.threadId) {
    val scroll = rememberLazyListState()
    remember(scroll) { ConversationViewport(scroll) }
}

@Composable
internal fun Conversation(
    state: ConversationState,
    onOlder: (() -> Unit)? = null,
    parse: (String) -> List<ReplyBlock> = ::parseReply,
    viewport: ConversationViewport = rememberConversationViewport(state),
) = key(viewport) {
    val renderer = remember(parse) { ReplyRenderer(parse) }
    val rows = remember(state.items.groupingKey) {
        conversationRows(state.items.values).asReversed().map(::ConversationRowKeys)
    }
    val list = viewport.scroll
    // In a reversed list, a tall reply grows *above* the bottom anchor. If
    // reading within it, keep its top in place as more lines arrive.
    LaunchedEffect(list) {
        var previous: Pair<Any, Int>? = null
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo.firstOrNull {
                it.index == list.firstVisibleItemIndex && it.contentType == "agentMessage"
            }
                ?.let { it.key to it.size }
        }.collect { row ->
            val old = previous
            previous = row
            if (row != null && old != null && old.first == row.first &&
                !list.isScrollInProgress && list.firstVisibleItemScrollOffset > 0
            ) {
                val growth = row.second - old.second
                if (growth > 0) list.requestScrollToItem(
                    list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + growth,
                )
            }
        }
    }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().testTag("conversation"),
        contentPadding = PaddingValues(12.dp),
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.lastError?.let { error ->
            item {
                Notice(error.string("message") ?: error.toString(), NoticeTone.ERROR)
            }
        }
        if (rows.isEmpty()) {
            item {
                Text(when {
                    state.submitting -> "正在处理…"
                    state.connection != ConnectionStatus.CONNECTED -> "连接 app-server 后开始对话。"
                    state.busy -> "正在等待回复…"
                    else -> "发送消息，或从历史会话中继续。"
                })
            }
        }
        items(rows, key = { it.key }, contentType = { it.contentType }) { keys ->
            val row = keys.resolve(state.items)
            // Keep expansion keyed to the first tool even when a reply takes over its row.
            val first = row.activity.firstOrNull()
            val open = first != null && viewport.expanded[first.key] == true
            val outcome = first?.turnId?.let { state.finishedTurns[it] }
            MessageRow(row, renderer, viewport.visibleOutputs, open, outcome) {
                if (first != null) {
                    if (open) viewport.expanded.remove(first.key) else viewport.expanded[first.key] = true
                }
            }
        }
        if (state.historyCursor != null && onOlder != null) {
            item {
                TextButton(
                    onClick = onOlder,
                    enabled = state.ready && !state.loadingHistory,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.loadingHistory) "正在加载…" else "加载更早回合") }
            }
        }
    }
}

@Composable
internal fun MessageRow(
    row: ConversationRow,
    renderer: ReplyRenderer,
    visibleOutputs: MutableMap<String, Boolean>,
    open: Boolean = false,
    outcome: String? = null,
    onToggle: () -> Unit = {},
) {
    val item = row.message
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (item != null) when (item.type) {
            "userMessage" -> Sized(Element.USER) {
                Surface(
                    Modifier.align(Alignment.End).fillMaxWidth(0.86f).wrapContentWidth(Alignment.End)
                        .semantics { contentDescription = "你" },
                    color = colors.secondaryContainer,
                    contentColor = colors.onSecondaryContainer,
                ) {
                    SelectionContainer {
                        Text(item.text, Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
                    }
                }
            }
            "agentMessage" -> Sized(Element.REPLY) {
                Box(Modifier.semantics { contentDescription = "Codex" }) {
                    if (currentDisplay().renderMarkdown) MarkdownReply(item, renderer)
                    else SelectionContainer { Text(item.text) }
                }
            }
            else -> ActivityDetail(item, visibleOutputs)
        }
        if (row.activity.isNotEmpty() || item?.type == "agentMessage") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (row.activity.isNotEmpty()) {
                    Box(Modifier.weight(1f)) { ActivityStrip(row, open, outcome, onToggle) }
                } else Sized(Element.SPEAKER) {
                    Text("Codex", Modifier.weight(1f), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall)
                }
                if (item != null) Sized(Element.REPLY) { CopyAction("复制原文", item.text) }
            }
        }
        if (open) row.activity.forEach { activity ->
            key(activity.key) { ActivityDetail(activity, visibleOutputs) }
        }
    }
}

@Composable
private fun ActivityStrip(
    row: ConversationRow,
    open: Boolean,
    outcome: String? = null,
    onToggle: () -> Unit,
) = Sized(Element.ACTIVITY) {
    val colors = MaterialTheme.colorScheme
    val label = remember(row.activity, outcome, colors.error, colors.tertiary) {
        val summary = row.summary(outcome)
        buildAnnotatedString {
            append(summary.categories)
            if (summary.failures > 0) {
                append(" · ")
                withStyle(SpanStyle(color = colors.error, fontWeight = FontWeight.Bold)) {
                    append("${summary.failures} 项失败")
                }
            }
            if (summary.declined > 0) append(" · ${summary.declined} 项已拒绝")
            if (summary.interrupted > 0) append(" · ${summary.interrupted} 项已中断")
            if (summary.running) append(" · 进行中")
            if (summary.turn != null) {
                append(" · ")
                val color = if (outcome == "failed") colors.error else colors.tertiary
                withStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold)) { append(summary.turn) }
            }
        }
    }
    Surface(color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.testTag("activityStrip")
                .semantics { stateDescription = if (open) "已展开" else "已收起" }
                .clickable(role = Role.Button, onClickLabel = if (open) "收起过程" else "展开过程", onClick = onToggle)
                .touchHeight()
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ActivityDetail(
    item: StreamItem,
    visibleOutputs: MutableMap<String, Boolean>,
) = Sized(item.activityElement ?: Element.TOOLS) {
    val colors = MaterialTheme.colorScheme
    val status = item.activityStatus
    val container = when (status) {
        ActivityStatus.FAILED -> colors.errorContainer
        ActivityStatus.DECLINED, ActivityStatus.INTERRUPTED -> colors.tertiaryContainer
        else -> colors.surfaceVariant
    }
    Surface(Modifier.fillMaxWidth(), color = container) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
            val label = if (item.activityElement != null) item.activityLabel else item.type
            val result = if (item.activityElement != null) status?.label ?: item.status else item.status
            Text(listOfNotNull(label, result).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
            if (item.text.isNotEmpty()) SelectionContainer {
                Text(item.text, style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (item.type == "commandExecution") FontFamily.Monospace else null)
            }
            if (item.output.isNotEmpty()) Sized(Element.OUTPUT) {
                val expanded = visibleOutputs[item.key] == true
                ToolOutput(item, expanded) {
                    if (expanded) visibleOutputs.remove(item.key) else visibleOutputs[item.key] = true
                }
            }
        }
    }
}

@Composable
private fun ToolOutput(item: StreamItem, expanded: Boolean, onToggle: () -> Unit) {
    if (item.outputTruncated) {
        Text("输出过长，仅保留并复制末尾部分。", style = MaterialTheme.typography.labelSmall)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // Reserve the copy target even when the label wraps. Long logs can be
        // copied without expanding them or moving the conversation viewport.
        Box(
            Modifier.weight(1f)
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .clickable(role = Role.Button, onClick = onToggle)
                .touchHeight()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(if (expanded) "收起输出" else "查看输出", color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge)
        }
        CopyAction(if (item.outputTruncated) "复制输出末尾" else "复制输出", item.output)
    }
    if (expanded) SelectionContainer {
        Text(item.output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    }
}
