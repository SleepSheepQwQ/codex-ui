package dev.codexui.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.string

@Composable
fun Conversation(state: ConversationState, onOlder: (() -> Unit)? = null) = key(state.threadId) {
    val rows = remember(state.items) { state.items.values.toList().asReversed() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.lastError?.let { error ->
            item {
                Text(error.string("message") ?: error.toString(), color = MaterialTheme.colorScheme.error)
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
        items(rows, key = { it.key }, contentType = { it.type }) { Message(it) }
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
private fun Message(item: StreamItem) {
    val label = when (item.type) {
        "userMessage" -> "你"
        "agentMessage" -> "Codex"
        "reasoning" -> "推理"
        "commandExecution" -> "命令"
        "fileChange" -> "文件变更"
        "webSearch" -> "网页搜索"
        "mcpToolCall", "dynamicToolCall" -> "工具调用"
        "plan" -> "计划"
        else -> item.type
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (item.type == "userMessage") MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(10.dp)) {
            val status = item.status ?: if (item.completed) null else "…"
            Text(listOfNotNull(label, status).joinToString(" · "), style = MaterialTheme.typography.labelLarge)
            SelectionContainer { Text(item.text) }
            if (item.output.isNotEmpty()) {
                var expanded by remember(item.key) { mutableStateOf(false) }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起输出" else "查看输出")
                }
                if (expanded) SelectionContainer {
                    Text(item.output, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
