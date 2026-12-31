package dev.codexui.ui.plugin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.PluginDefaults
import dev.codexui.plugin.ShortcutSlot
import dev.codexui.ui.ScaledMenu
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.touchHeight

// Keep script source only in memory. Every action that could replace the
// active draft, including either back button, goes through the same guard.
internal class PluginEdits(initialId: String? = null) {
    var selectedId by mutableStateOf(initialId)
    var draft by mutableStateOf<PluginDefinition?>(null)
    var pending by mutableStateOf<(() -> Unit)?>(null)
        private set

    fun change(action: () -> Unit) {
        if (draft == null) action() else pending = action
    }

    fun cancel() { pending = null }

    fun discard() {
        val action = pending ?: return
        pending = null
        draft = null
        action()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginEditor(
    edits: PluginEdits,
    plugins: List<PluginDefinition>,
    running: Set<String>,
    logs: List<String>,
    onAdd: () -> String,
    onReset: () -> Unit,
    onSave: (PluginDefinition) -> Unit,
    onDelete: (String) -> Unit,
    onRun: (PluginDefinition) -> Unit,
    onStop: (String) -> Unit,
) = Sized(Element.PLUGINS) {
    val selected = plugins.firstOrNull { it.id == edits.selectedId } ?: plugins.firstOrNull()
    if (edits.pending != null) {
        AlertDialog(
            onDismissRequest = edits::cancel,
            title = { Text("脚本尚未保存") },
            text = { Text("继续将丢弃本次编辑。") },
            confirmButton = { TextButton(onClick = edits::discard) { Text("丢弃修改") } },
            dismissButton = { TextButton(onClick = edits::cancel) { Text("继续编辑") } },
        )
    }

    Text("插件脚本", style = MaterialTheme.typography.titleMedium)
    Text(
        "脚本在原生沙箱中运行，只能访问 ctx.* 和白名单 api.*；默认关闭的脚本不会监听事件。",
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { edits.change { edits.selectedId = onAdd() } }) { Text("新建") }
        OutlinedButton(onClick = { edits.change { onReset(); edits.selectedId = null } }) { Text("恢复内置") }
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        plugins.forEach { plugin ->
            val active = plugin.id == selected?.id
            FlowRow(modifier = Modifier.fillMaxWidth()) {
                Checkbox(
                    checked = plugin.enabled,
                    onCheckedChange = {
                        onSave(plugin.copy(enabled = it))
                    },
                )
                TextButton(onClick = {
                    if (!active) edits.change { edits.selectedId = plugin.id }
                }) {
                    Text(
                        if (active) "▶ ${plugin.name} · ${plugin.trigger}"
                        else "${plugin.name} · ${plugin.trigger}",
                        color = if (active) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
                val busy = plugin.id in running
                TextButton(enabled = !busy && !(active && edits.draft != null), onClick = { onRun(plugin) }) { Text("运行") }
                TextButton(enabled = busy, onClick = { onStop(plugin.id) }) { Text("停止") }
                TextButton(onClick = {
                    if (active) edits.change {
                        onDelete(plugin.id)
                        edits.selectedId = null
                    } else onDelete(plugin.id)
                }) { Text("删") }
            }
        }
    }
    if (selected != null) {
        // The enable checkbox commits immediately, independently of the text draft.
        val draft = edits.draft?.copy(enabled = selected.enabled) ?: selected
        fun edit(next: PluginDefinition) {
            edits.draft = next.takeUnless { it == selected }
        }
        fun save(): PluginDefinition {
            val next = draft.copy(name = draft.name.ifBlank { "未命名插件" })
            onSave(next)
            edits.draft = null
            return next
        }
        OutlinedTextField(
            value = draft.name,
            onValueChange = { edit(draft.copy(name = it)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RectangleShape,
            label = { Text("插件名称") },
        )
        TriggerPicker(draft.trigger) { edit(draft.copy(trigger = it)) }
        Text("快捷入口 · 保存并启用后显示，点击只打开脚本", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (slot in ShortcutSlot.entries) {
                val checked = slot.key in draft.shortcuts
                Row(
                    Modifier.testTag("shortcut:${slot.key}").toggleable(checked, role = Role.Checkbox) {
                        edit(draft.copy(shortcuts = if (it) draft.shortcuts + slot.key else draft.shortcuts - slot.key))
                    }.touchHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked, onCheckedChange = null)
                    Text(slot.title)
                }
            }
        }
        Sized(Element.SCRIPT) {
            OutlinedTextField(
                value = draft.code,
                onValueChange = { edit(draft.copy(code = it)) },
                modifier = Modifier.fillMaxWidth().testTag("pluginCode"),
                minLines = 8,
                maxLines = 16,
                shape = RectangleShape,
                label = { Text("脚本代码") },
                supportingText = { Text("支持 var/let、if、while、for、function、箭头函数和 await。") },
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = { save() },
                shape = RectangleShape,
            ) { Text("保存") }
            OutlinedButton(
                enabled = selected.id !in running,
                onClick = { onRun(save()) },
                shape = RectangleShape,
            ) { Text("保存并运行") }
        }
    }
    Sized(Element.LOG) {
        Text("运行日志", style = MaterialTheme.typography.titleSmall)
        if (logs.isEmpty()) Text("暂无日志", style = MaterialTheme.typography.bodySmall)
        else logs.takeLast(12).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun TriggerPicker(value: String, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        OutlinedButton(
            onClick = { expanded = true },
            shape = RectangleShape,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("触发：$value") }
        ScaledMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            PluginDefaults.triggers.forEach { trigger ->
                DropdownMenuItem(
                    text = { Text(trigger) },
                    onClick = {
                        onChange(trigger)
                        expanded = false
                    },
                )
            }
        }
    }
}
