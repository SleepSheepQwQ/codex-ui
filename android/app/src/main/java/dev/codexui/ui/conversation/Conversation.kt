package dev.codexui.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.string
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.renderMarkdown
import dev.codexui.ui.settings.touchHeight

internal class ConversationReadingState(val scroll: LazyListState) {
    // A tool-only row gets a new lazy key when the reply arrives. Track its
    // expansion by the tool's key, independently of the row and its position.
    val expanded = mutableStateMapOf<String, Boolean>()
    val visibleOutputs = mutableStateMapOf<String, Boolean>()
}

@Composable
internal fun rememberConversationReadingState(state: ConversationState): ConversationReadingState =
    key(state.endpoint, state.threadId) {
        val scroll = rememberLazyListState()
        remember(scroll) { ConversationReadingState(scroll) }
    }

@Composable
internal fun Conversation(
    state: ConversationState,
    onOlder: (() -> Unit)? = null,
    reading: ConversationReadingState = rememberConversationReadingState(state),
    parse: (String) -> List<ReplyBlock> = ::parseReply,
) = key(state.endpoint, state.threadId) {
    val renderer = remember(parse) { ReplyRenderer(parse) }
    val rows = remember(state.items) { conversationRows(state.items.values).asReversed() }
    val expanded = reading.expanded
    val visibleOutputs = reading.visibleOutputs
    // A tall streaming reply grows above the reverse list's bottom anchor.
    // Keep earlier lines in place only if the reader has scrolled away.
    val list = reading.scroll
    LaunchedEffect(list) {
        var previous: Pair<Any, Int>? = null
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo.firstOrNull {
                it.index == list.firstVisibleItemIndex && it.contentType == "agentMessage"
            }?.let { it.key to it.size }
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
        modifier = Modifier.fillMaxSize().testTag("conversation"),
        state = list,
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
        items(rows, key = { it.key }, contentType = { it.message?.type ?: "activity" }) { row ->
            Column {
                row.message?.let { Message(it, visibleOutputs, renderer) }
                if (row.activity.isNotEmpty()) {
                    // The first activity keeps its key when a streaming reply appears.
                    val id = row.activity.first().key
                    val open = expanded[id] == true
                    val outcome = row.activity.first().turnId?.let { state.finishedTurns[it] }
                    ActivityStrip(row, open, outcome) {
                        if (open) expanded.remove(id) else expanded[id] = true
                    }
                    if (open) row.activity.forEach { item ->
                        key(item.key) { ActivityDetail(item, visibleOutputs) }
                    }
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
private fun Message(item: StreamItem, visibleOutputs: MutableMap<String, Boolean>, renderer: ReplyRenderer) {
    val colors = MaterialTheme.colorScheme
    val (label, element, container) = when (item.type) {
        "userMessage" -> Triple("你", Element.USER, colors.secondaryContainer)
        "agentMessage" -> Triple("Codex", Element.REPLY, colors.primaryContainer)
        else -> return ActivityDetail(item, visibleOutputs)
    }
    Sized(element) {
        Surface(Modifier.fillMaxWidth(), color = container) {
            Column(Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Sized(Element.SPEAKER) {
                        val status = item.status ?: if (item.completed) null else "…"
                        Text(listOfNotNull(label, status).joinToString(" · "), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge)
                    }
                    if (element == Element.REPLY) CopyAction("复制原文", item.text)
                }
                if (element == Element.REPLY && renderMarkdown()) MarkdownReply(item, renderer)
                else SelectionContainer { Text(item.text) }
            }
        }
    }
}

@Composable
internal fun ActivityStrip(
    row: ConversationRow,
    open: Boolean,
    outcome: String? = null,
    onToggle: () -> Unit,
) = Sized(Element.ACTIVITY) {
    val colors = MaterialTheme.colorScheme
    val segments = activitySegments(row.activity)
    val status = when {
        outcome == "failed" -> "回合失败"
        outcome == "interrupted" -> "回合已中断"
        row.activity.any { it.status?.equals("declined", ignoreCase = true) == true } -> "已拒绝"
        row.activity.any { it.status?.equals("interrupted", ignoreCase = true) == true } -> "已中断"
        row.activity.any { it.activityFailed } -> "失败"
        row.activity.any { !it.completed } -> "进行中"
        else -> null
    }
    Surface(color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.testTag("activityStrip")
                .clickable(role = Role.Button, onClickLabel = if (open) "收起过程" else "展开过程", onClick = onToggle)
                .touchHeight()
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                segments.forEachIndexed { index, segment ->
                    val segmentColor = if (segment.failed) activityRedContainer() else activityBlueContainer()
                    val textColor = if (segment.failed) activityRedText() else activityBlueText()
                    Surface(
                        color = segmentColor,
                        contentColor = textColor,
                        modifier = Modifier
                            .testTag("activitySegment:$index")
                            .semantics(mergeDescendants = true) {
                                contentDescription = "${segment.text} · ${if (segment.failed) "失败" else "成功"}"
                            },
                    ) {
                        Text(
                            segment.text,
                            Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (status != null) Text(status, style = MaterialTheme.typography.labelSmall)
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(16.dp))
        }
    }
}

private fun activityBlueContainer(): Color = Color(0xFFDCEBFF)
private fun activityBlueText(): Color = Color(0xFF174A82)
private fun activityRedContainer(): Color = Color(0xFFFFE0E0)
private fun activityRedText(): Color = Color(0xFF8C1D2B)

@Composable
private fun ActivityDetail(
    item: StreamItem,
    visibleOutputs: MutableMap<String, Boolean>,
) = Sized(item.activityElement ?: Element.TOOLS) {
    val colors = MaterialTheme.colorScheme
    val container = when (item.status) {
        "failed" -> colors.errorContainer
        "declined", "interrupted" -> colors.tertiaryContainer
        else -> colors.surfaceVariant
    }
    Surface(Modifier.fillMaxWidth(), color = container) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
            val label = if (item.activityElement != null) item.activityLabel else item.type
            val status = item.status?.takeUnless { item.completed && it == "inProgress" }
            Text(listOfNotNull(label, status).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
            if (item.text.isNotEmpty()) SelectionContainer {
                Text(item.text, style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (item.type == "commandExecution") FontFamily.Monospace else null)
            }
            if (item.output.isNotEmpty()) Sized(Element.OUTPUT) {
                val expanded = visibleOutputs[item.key] == true
                TextButton(onClick = {
                    if (expanded) visibleOutputs.remove(item.key) else visibleOutputs[item.key] = true
                }) {
                    Text(if (expanded) "收起输出" else "查看输出")
                }
                if (expanded) SelectionContainer {
                    Text(item.output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
