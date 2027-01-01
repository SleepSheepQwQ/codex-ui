package dev.codexui.ui.conversation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.string
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.controls.TextButton
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.renderMarkdown
import dev.codexui.ui.settings.touchHeight
import dev.codexui.ui.settings.touchTarget

internal class ConversationReadingState(val scroll: LazyListState) {
    // A tool-only row gets a new lazy key when the reply arrives. Track its
    // expansion by the tool's key, independently of the row and its position.
    val expanded = mutableStateMapOf<String, ActivityExpansion>()
    val visibleOutputs = mutableStateMapOf<String, Boolean>()
}

@Composable
internal fun rememberConversationReadingState(state: ConversationState): ConversationReadingState =
    key(state.endpoint, state.threadId) {
        val scroll = rememberLazyListState()
        remember(scroll) { ConversationReadingState(scroll) }
    }

@Composable
internal fun TrackReplyGrowth(list: LazyListState) {
    // A tall streaming reply grows above the reverse list's bottom anchor.
    // Keep earlier lines in place only if the reader has scrolled away.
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
}

@Composable
internal fun Conversation(
    state: ConversationState,
    onOlder: (() -> Unit)? = null,
    reading: ConversationReadingState = rememberConversationReadingState(state),
    parse: (String) -> List<ReplyBlock> = ::parseReply,
    onOpenThread: ((String, String) -> Unit)? = null,
) = key(state.endpoint, state.threadId) {
    val renderer = remember(parse) { ReplyRenderer(parse) }
    val rows = remember(state.items) { conversationRows(state.items.values).asReversed() }
    val expanded = reading.expanded
    val visibleOutputs = reading.visibleOutputs
    val list = reading.scroll
    TrackReplyGrowth(list)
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
                    val expansion = expanded[id] ?: ActivityExpansion.Closed
                    val segments = activitySegments(row.activity)
                    val outcome = row.activity.first().turnId?.let { state.finishedTurns[it] }
                    ActivityStrip(row, expansion, outcome, segments) {
                        if (it == ActivityExpansion.Closed) expanded.remove(id) else expanded[id] = it
                    }
                    for (segment in segments) {
                        if (expansion.shows(segment)) for (item in segment.items) {
                            key(item.key) { ActivityDetail(item, visibleOutputs, onOpenThread) }
                        }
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
internal fun Message(item: StreamItem, visibleOutputs: MutableMap<String, Boolean>, renderer: ReplyRenderer) {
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
    expansion: ActivityExpansion = ActivityExpansion.Closed,
    outcome: String? = null,
    segments: List<ActivitySegment> = activitySegments(row.activity),
    onChange: (ActivityExpansion) -> Unit,
) = Sized(Element.ACTIVITY) {
    val colors = MaterialTheme.colorScheme
    val allOpen = segments.all(expansion::shows)
    val turnNotice = when (outcome) {
        "failed" -> "回合失败"
        "interrupted" -> "回合已中断"
        else -> null
    }
    Surface(color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.testTag("activityStrip").touchHeight().padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Group in execution order. Only the strip reads newest first, not the details.
            ActivityLabels(segments.asReversed(), row.activityNotice, turnNotice, Modifier.weight(1f), expansion, onChange)
            val action = if (allOpen) "收起过程" else "展开过程"
            Box(
                Modifier.testTag("activityToggleAll").size(touchTarget())
                    .semantics { contentDescription = action }
                    .clickable(role = Role.Button) {
                        onChange(if (allOpen) ActivityExpansion.Closed else ActivityExpansion.All)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (allOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun ActivityLabel(
    index: Int,
    segment: ActivitySegment,
    expansion: ActivityExpansion,
    onChange: (ActivityExpansion) -> Unit,
) = key(segment.items.first().key) {
    val expandable = segment.expandable
    val target = touchTarget()
    val interaction = if (!expandable) Modifier else Modifier
        .clickable(role = Role.Button) { onChange(expansion.toggle(segment)) }
        .sizeIn(minWidth = target, minHeight = target)
    Box(
        Modifier.testTag("activitySegment:$index").semantics(mergeDescendants = true) {
            contentDescription = segment.description
            if (expandable) selected = expansion.shows(segment)
        }.then(interaction),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = if (segment.failed) activityRedContainer() else activityBlueContainer(),
            contentColor = if (segment.failed) activityRedText() else activityBlueText(),
        ) {
            Text(segment.text, Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ActivityLabels(
    segments: List<ActivitySegment>,
    activityNotice: String?,
    turnNotice: String?,
    modifier: Modifier,
    expansion: ActivityExpansion,
    onChange: (ActivityExpansion) -> Unit,
) {
    val hasHistory = segments.size > 1
    val hasNotice = activityNotice != null || turnNotice != null
    val minHistory = touchTarget()
    // Reserve the newest label's actual width, even while browsing older steps.
    Layout(modifier = modifier, content = {
        ActivityLabel(0, segments.first(), expansion, onChange)
        if (hasHistory) {
            Row(
                Modifier.testTag("activityHistory").horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (index in 1..segments.lastIndex) ActivityLabel(index, segments[index], expansion, onChange)
            }
        }
        if (hasNotice) Column {
            if (activityNotice != null) Text(activityNotice, style = MaterialTheme.typography.labelSmall)
            if (turnNotice != null) Text(turnNotice, style = MaterialTheme.typography.labelSmall)
        }
    }) { children, constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = 2.dp.roundToPx()
        val latest = children.first().measure(loose)
        val note = if (hasNotice) children.last().measure(loose) else null
        val room = width - latest.width
        val historyMin = if (hasHistory) minHistory.roundToPx() + gap else 0
        val noteSpace = if (note == null) 0 else note.width + 6.dp.roundToPx()
        val wrapNote = note != null && room < historyMin + noteSpace
        val wrapHistory = hasHistory && room < historyMin
        val historyWidth = if (wrapHistory) width else room - gap - (if (wrapNote) 0 else noteSpace)
        val history = if (hasHistory) children[1].measure(loose.copy(maxWidth = historyWidth)) else null
        val line = maxOf(latest.height, if (wrapHistory) 0 else history?.height ?: 0,
            if (wrapNote) 0 else note?.height ?: 0)
        val rowsHeight = if (wrapHistory) line + gap + requireNotNull(history).height else line
        val height = if (wrapNote) rowsHeight + gap + requireNotNull(note).height else rowsHeight
        layout(width, height) {
            latest.placeRelative(0, (line - latest.height) / 2)
            if (history != null) {
                if (wrapHistory) history.placeRelative(0, line + gap)
                else history.placeRelative(latest.width + gap, (line - history.height) / 2)
            }
            if (note != null) {
                if (wrapNote) note.placeRelative(0, rowsHeight + gap)
                else note.placeRelative(width - note.width, (line - note.height) / 2)
            }
        }
    }
}

private fun activityBlueContainer(): Color = Color(0xFFDCEBFF)
private fun activityBlueText(): Color = Color(0xFF174A82)
private fun activityRedContainer(): Color = Color(0xFFFFE0E0)
private fun activityRedText(): Color = Color(0xFF8C1D2B)

@Composable
internal fun ActivityDetail(
    item: StreamItem,
    visibleOutputs: MutableMap<String, Boolean>,
    onOpenThread: ((String, String) -> Unit)? = null,
) = Sized(item.activityElement ?: Element.TOOLS) {
    val colors = MaterialTheme.colorScheme
    val status = item.activityStatus
    val container = when (status) {
        ActivityStatus.FAILED -> colors.errorContainer
        ActivityStatus.DECLINED, ActivityStatus.INTERRUPTED, ActivityStatus.CANCELLED -> colors.tertiaryContainer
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
            val collaboration = item.collaboration
            if (onOpenThread != null && collaboration?.navigationAllowed == true) {
                collaboration.targets.forEach { target ->
                    TextButton(
                        onClick = { onOpenThread(item.key, target.threadId) },
                        modifier = Modifier.testTag("collaboration:${item.key}:${target.threadId}"),
                    ) { Text("打开子会话 · ${target.threadId}") }
                }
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
