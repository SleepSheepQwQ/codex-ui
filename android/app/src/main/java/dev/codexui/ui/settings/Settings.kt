package dev.codexui.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.plugin.PluginLink
import dev.codexui.ui.ScaledMenu
import dev.codexui.ui.SettingsState
import dev.codexui.ui.countCommit
import dev.codexui.ui.conversation.CopyAction

internal enum class SettingsPage(val title: String) {
    HOME("设置"), PERMISSIONS("审批与权限"), CONNECTION("连接管理"), PLUGINS("脚本与插件"),
}

internal val ConnectionStatus.label: String get() = when (this) {
    ConnectionStatus.DISCONNECTED -> "未连接"
    ConnectionStatus.CONNECTING -> "连接中"
    ConnectionStatus.INITIALIZING -> "初始化中"
    ConnectionStatus.RECONNECTING -> "等待重连"
    ConnectionStatus.RESTORING -> "恢复会话中"
    ConnectionStatus.CONNECTED -> "已连接"
    ConnectionStatus.ERROR -> "连接失败"
}

internal data class ModelSelection(
    val model: String,
    val effort: String,
    val models: List<ModelOption> = emptyList(),
    val efforts: List<String> = emptyList(),
)

internal fun ConversationState.modelSelection(): ModelSelection {
    val unavailable = when {
        connection != ConnectionStatus.CONNECTED -> connection.label
        resumeFailed -> "会话恢复失败"
        creatingThread -> "正在新建会话"
        loadingModels -> "正在加载模型"
        pendingChoice -> "已保存的选择待核对"
        models.isEmpty() -> "模型列表不可用"
        else -> null
    }
    if (unavailable != null) return ModelSelection(unavailable, unavailable)
    val selected = models.firstOrNull { it.id == model }
    val supported = selected?.supportedEfforts.orEmpty()
    val effortLabel = when {
        selected == null -> "请先选择模型"
        supported.isEmpty() -> "无可选档位"
        effort == null -> "服务端默认"
        effort !in supported -> "待核对"
        else -> effort
    }
    return ModelSelection(selected?.id ?: "待核对", effortLabel,
        if (ready) models else emptyList(), if (ready) supported else emptyList())
}

@Composable
internal fun SettingsHome(
    scroll: ScrollState,
    details: Boolean,
    toggleDetails: () -> Unit,
    navigate: (SettingsPage) -> Unit,
    openDisplay: () -> Unit,
    state: SettingsState,
    enabledPlugins: Int,
    runningPlugins: Int,
    shortcuts: List<PluginLink>,
    openPlugin: (String) -> Unit,
    selectModel: (String) -> Unit,
    selectEffort: (String) -> Unit,
) = Sized(Element.SETTINGS) {
    countCommit("settings")
    Column(
        Modifier.fillMaxWidth().testTag("settingsHome").verticalScroll(scroll).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val selection = state.selection
        key(state.endpoint, state.threadId, selection) {
            Sized(Element.MODEL) {
                Picker("模型", selection.model, selection.models.associate { it.id to it.displayName }, selectModel)
            }
            Sized(Element.EFFORT) {
                Picker("推理强度", selection.effort, selection.efforts.associateWith { it }, selectEffort)
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggleDetails).touchHeight(),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("详细信息", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Icon(if (details) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        if (details) "收起详情" else "展开详情")
                }
                if (details) SessionDetails(state)
            }
        }
        Category(SettingsPage.PERMISSIONS.title, "审批与沙箱 · 待核对") { navigate(SettingsPage.PERMISSIONS) }
        Category("显示与布局", currentDisplay().summary, openDisplay)
        Category(SettingsPage.CONNECTION.title, state.connection.label) { navigate(SettingsPage.CONNECTION) }
        val activity = if (runningPlugins == 0) "空闲" else "运行中 $runningPlugins"
        Category(SettingsPage.PLUGINS.title, "已启用 $enabledPlugins · $activity") { navigate(SettingsPage.PLUGINS) }
        if (shortcuts.isNotEmpty()) {
            Text("插件快捷入口", style = MaterialTheme.typography.labelMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shortcuts, key = { it.id }) { link ->
                    OutlinedButton(
                        onClick = { openPlugin(link.id) },
                        modifier = Modifier.testTag("settingsPlugin:${link.id}").touchHeight().widthIn(max = 200.dp),
                    ) {
                        Text(link.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionDetails(state: SettingsState) {
    val active = state.active
    val usage = state.usage.takeIf { active }
    val cwd = state.cwd?.takeIf { active && it.isNotBlank() }
    Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("上下文：${usage?.lastInputTokens ?: "—"} / ${usage?.modelContextWindow ?: "—"}")
        Text("剩余上下文：${usage?.freeTokens ?: "—"}")
        Text("累计 Token：${usage?.totalTokens ?: "—"}")
        Text("输出：${usage?.outputTokens ?: "—"} · 最近缓存：${usage?.lastCachedInputTokens ?: "—"}")
        Text(when {
            !active -> "已结束回合：—"
            state.knownTurnCount == null -> "已结束回合：${state.turnCount}（部分历史）"
            else -> "已结束回合：${state.turnCount}"
        })
        SelectionContainer {
            Text("会话 ID：${state.threadId.takeIf { active } ?: "—"}", style = MaterialTheme.typography.bodyMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f)) {
                Text("工作目录：${cwd ?: "—"}", style = MaterialTheme.typography.bodyMedium)
            }
            if (cwd != null) CopyAction("复制工作目录", cwd)
        }
    }
}

@Composable
private fun Category(title: String, summary: String, open: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).touchHeight().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }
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
