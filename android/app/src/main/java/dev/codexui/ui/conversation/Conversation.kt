package dev.codexui.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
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
internal fun rememberConversationViewport(state: ConversationState) =
    rememberConversationViewport(state.endpoint, state.threadId)

@Composable
internal fun rememberConversationViewport(endpoint: String, threadId: String?) = key(endpoint, threadId) {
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
    val expanded = viewport.expanded.toMap()
    val layout = remember(rows, expanded) { ChatLayout(rows, expanded) }
    val outputIndex = remember { OutputIndex() }
    val ranges = if (viewport.visibleOutputs.isEmpty()) emptyMap() else buildMap<String, List<IntRange>> {
        for (id in viewport.visibleOutputs.keys) {
            if (!layout.showsTool(id)) continue
            val output = state.items[id]?.output ?: continue
            put(id, outputIndex.ranges(id, output))
        }
    }
    val entries = remember(layout, ranges) { layout.entries(ranges) }
    val pendingAnchor = remember { mutableStateOf<ToggleAnchor?>(null) }
    SideEffect {
        outputIndex.retain(ranges.keys)
        // requestScrollToItem applies to the *next* measure. Calling it in
        // onClick can scroll the old list and pin an unrelated turn by key.
        pendingAnchor.value?.let { anchor ->
            pendingAnchor.value = null
            anchor.resolve(entries, if (state.lastError == null) 0 else 1)?.let { list.requestScrollToItem(it) }
        }
    }
    fun anchorToggle(key: String, count: Int, opening: Boolean, show: Int) {
        val index = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.index ?: return
        pendingAnchor.value = when {
            opening && (index == 0 || count > show) -> ToggleAnchor(key, index + count, minOf(count, show))
            !opening && list.firstVisibleItemIndex in (index - count) until index -> ToggleAnchor(key, index - count, 0)
            else -> null
        }
    }
    var selecting by remember { mutableStateOf<String?>(null) }
    selecting?.let { id ->
        state.items[id]?.let { item ->
            AlertDialog(
                onDismissRequest = { selecting = null },
                title = { Text(if (item.outputTruncated) "选择输出末尾" else "选择输出") },
                text = { ContinuousOutput(item.output) },
                confirmButton = { TextButton(onClick = { selecting = null }) { Text("关闭") } },
            )
        }
    }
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
        items(entries, key = { it.key }, contentType = { it.contentType }) { entry ->
            when (entry) {
                is ChatEntry.Body -> {
                    val item = state.items.getValue(entry.key)
                    MessageRow(remember(item) { ConversationRow(item) }, renderer, viewport.visibleOutputs,
                        showActions = entry.row.activity.isEmpty())
                }
                is ChatEntry.Strip -> {
                    val resolver = remember(entry.row) { VisibleStrip(entry.row) }
                    val row = resolver.resolve(state.items)
                    val first = row.activity.first()
                    val open = expanded[first.key] == true
                    MessageActions(row, open, first.turnId?.let { state.finishedTurns[it] }) {
                        // Reopening a strip restores its previously open logs.
                        val count = row.activity.sumOf {
                            1 + if (viewport.visibleOutputs[it.key] == true)
                                outputIndex.ranges(it.key, it.output).size else 0
                        }
                        anchorToggle(entry.key, count, !open, if (count > 4) 2 else 4)
                        if (open) viewport.expanded.remove(first.key) else viewport.expanded[first.key] = true
                    }
                }
                is ChatEntry.Tool -> {
                    val id = entry.id
                    val item = state.items.getValue(id)
                    val blocks = ranges[id].orEmpty().size
                    ActivityDetail(item, viewport.visibleOutputs, outputBlocks = blocks,
                        onSelect = remember(id) { { selecting = id } },
                        onOutputChange = remember(id, item.output, blocks) {
                            { opening: Boolean ->
                                val count = if (opening) outputIndex.ranges(id, item.output).size else blocks
                                anchorToggle(entry.key, count, opening, 1)
                            }
                        })
                }
                is ChatEntry.Output -> {
                    val item = state.items.getValue(entry.id)
                    val text = remember(item.output, entry.range) { item.output.substring(entry.range) }
                    OutputBlock(entry.key, text, item.containerColor())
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

// Keep a single selectable string across lazy block boundaries. Apply the
// output override inside the dialog, independently of the surrounding tool.
@Composable
internal fun ContinuousOutput(text: String) = Sized(Element.OUTPUT) {
    SelectionContainer {
        Text(text, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
            .testTag("continuousOutput"), fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun OutputBlock(key: String, text: String, color: androidx.compose.ui.graphics.Color) = Sized(Element.OUTPUT) {
    Surface(Modifier.fillMaxWidth(), color = color) {
        SelectionContainer {
            Text(text, Modifier.padding(horizontal = 10.dp).testTag(key),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun MessageRow(
    row: ConversationRow,
    renderer: ReplyRenderer,
    visibleOutputs: SnapshotStateMap<String, Boolean>,
    open: Boolean = false,
    outcome: String? = null,
    showActions: Boolean = true,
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
        if (showActions && (row.activity.isNotEmpty() || item?.type == "agentMessage")) {
            MessageActions(row, open, outcome, onToggle)
        }
        if (open) row.activity.forEach { activity ->
            key(activity.key) { ActivityDetail(activity, visibleOutputs) }
        }
    }
}

@Composable
private fun MessageActions(row: ConversationRow, open: Boolean, outcome: String?, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (row.activity.isNotEmpty()) {
            Box(Modifier.weight(1f)) { ActivityStrip(row, open, outcome, onToggle) }
        } else Sized(Element.SPEAKER) {
            Text("Codex", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall)
        }
        row.message?.let { item -> Sized(Element.REPLY) { CopyAction("复制原文", item.text) } }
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

@Composable private fun StreamItem.containerColor(): androidx.compose.ui.graphics.Color {
    val colors = MaterialTheme.colorScheme
    return when (activityStatus) {
        ActivityStatus.FAILED -> colors.errorContainer
        ActivityStatus.DECLINED, ActivityStatus.INTERRUPTED -> colors.tertiaryContainer
        else -> colors.surfaceVariant
    }
}

@Composable
private fun ActivityDetail(
    item: StreamItem,
    visibleOutputs: SnapshotStateMap<String, Boolean>,
    outputBlocks: Int? = null, // The display settings sample renders its output inline.
    onSelect: () -> Unit = {},
    onOutputChange: (Boolean) -> Unit = {},
) = Sized(item.activityElement ?: Element.TOOLS) {
    val status = item.activityStatus
    Surface(Modifier.fillMaxWidth(), color = item.containerColor()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
            val label = if (item.activityElement != null) item.activityLabel else item.type
            val result = if (item.activityElement != null) status?.label ?: item.status else item.status
            Text(listOfNotNull(label, result).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
            if (item.text.isNotEmpty()) SelectionContainer {
                Text(item.text, style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (item.type == "commandExecution") FontFamily.Monospace else null)
            }
            if (item.output.isNotEmpty()) Sized(Element.OUTPUT) {
                val expanded = if (outputBlocks == null) visibleOutputs[item.key] == true else outputBlocks > 0
                ToolOutput(item, expanded, outputBlocks, onSelect) {
                    onOutputChange(!expanded)
                    if (expanded) visibleOutputs.remove(item.key) else visibleOutputs[item.key] = true
                }
            }
        }
    }
}

@Composable
private fun ToolOutput(item: StreamItem, expanded: Boolean, outputBlocks: Int?, onSelect: () -> Unit, onToggle: () -> Unit) {
    if (item.outputTruncated) {
        Text("输出过长，仅保留并复制末尾部分。", style = MaterialTheme.typography.labelSmall)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // Reserve the copy target even when the label wraps. Long logs can be
        // copied without expanding them or moving the conversation viewport.
        Box(
            Modifier.weight(1f).testTag("toggle:${item.key}")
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
    if (outputBlocks != null && outputBlocks > 1) {
        TextButton(onClick = onSelect) { Text("连续选词") }
    }
    if (expanded && outputBlocks == null) SelectionContainer {
        Text(item.output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    }
}
