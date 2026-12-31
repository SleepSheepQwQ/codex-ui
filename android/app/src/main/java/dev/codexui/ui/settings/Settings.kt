package dev.codexui.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConversationState
import dev.codexui.plugin.PluginDefinition
import dev.codexui.ui.ScaledMenu
import dev.codexui.ui.plugin.PluginEditor

@Composable
fun Settings(
    openDisplay: () -> Unit,
    connectionBar: (@Composable () -> Unit)?,
    state: ConversationState,
    plugins: List<PluginDefinition>,
    pluginLogs: List<String>,
    selectModel: (String) -> Unit,
    selectEffort: (String) -> Unit,
    onAddPlugin: () -> Unit,
    onResetPlugins: () -> Unit,
    onSavePlugin: (PluginDefinition) -> Unit,
    onDeletePlugin: (String) -> Unit,
    onRunPlugin: (PluginDefinition) -> Unit,
    onStopPlugin: (String) -> Unit,
    showPlugins: Boolean = true,
) = Sized(Element.SETTINGS) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = openDisplay, modifier = Modifier.fillMaxWidth()) { Text("显示与布局") }
        connectionBar?.let { bar -> Sized(null) { bar() } }
        val model = state.models.firstOrNull { it.id == state.model }
        Sized(Element.MODEL) {
            Picker("模型", state.model, state.models.associate { it.id to it.displayName }, selectModel)
        }
        val efforts = model?.supportedEfforts.orEmpty()
        Sized(Element.EFFORT) { Picker("推理强度", state.effort, efforts.associateWith { it }, selectEffort) }
        Text("当前会话", style = MaterialTheme.typography.titleMedium)
        Text(state.threadId ?: "未创建")
        state.cwd?.let { Text("工作目录：$it") }
        Text(when {
            state.threadId == null -> "已结束回合：—"
            state.knownTurnCount == null -> "已加载的结束回合：${state.turnCount}（部分历史）"
            else -> "已结束回合：${state.turnCount}"
        })
        val usage = state.usage
        Text("上下文：${usage?.lastInputTokens ?: "—"} / ${usage?.modelContextWindow ?: "—"}")
        Text("累计 Token：${usage?.totalTokens ?: "—"}")
        Text("输出：${usage?.outputTokens ?: "—"} · 最近缓存：${usage?.lastCachedInputTokens ?: "—"}")
        if (showPlugins) {
            PluginEditor(
                plugins = plugins,
                logs = pluginLogs,
                onAdd = onAddPlugin,
                onReset = onResetPlugins,
                onSave = onSavePlugin,
                onDelete = onDeletePlugin,
                onRun = onRunPlugin,
                onStop = onStopPlugin,
            )
        }
    }
}

@Composable
fun PluginPage(
    plugins: List<PluginDefinition>,
    pluginLogs: List<String>,
    onAddPlugin: () -> Unit,
    onResetPlugins: () -> Unit,
    onSavePlugin: (PluginDefinition) -> Unit,
    onDeletePlugin: (String) -> Unit,
    onRunPlugin: (PluginDefinition) -> Unit,
    onStopPlugin: (String) -> Unit,
) = Sized(Element.PLUGINS) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PluginEditor(
            plugins = plugins,
            logs = pluginLogs,
            onAdd = onAddPlugin,
            onReset = onResetPlugins,
            onSave = onSavePlugin,
            onDelete = onDeletePlugin,
            onRun = onRunPlugin,
            onStop = onStopPlugin,
        )
    }
}

@Composable
private fun Picker(label: String, value: String?, options: Map<String, String>, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = options.isNotEmpty(),
            shape = RectangleShape,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("$label：${value ?: "服务端默认"}") }
        ScaledMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(if (name == id) id else "$name · $id") },
                    onClick = { select(id); expanded = false },
                )
            }
        }
    }
}
