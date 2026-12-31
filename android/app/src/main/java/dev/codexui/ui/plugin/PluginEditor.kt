package dev.codexui.ui.plugin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.PluginDefaults
import dev.codexui.ui.ScaledMenu
import dev.codexui.ui.controls.Checkbox
import dev.codexui.ui.controls.DropdownMenuItem
import dev.codexui.ui.controls.OutlinedButton
import dev.codexui.ui.controls.OutlinedTextField
import dev.codexui.ui.controls.TextButton
import dev.codexui.ui.drawerField
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginEditor(
    plugins: List<PluginDefinition>,
    logs: List<String>,
    onAdd: () -> Unit,
    onReset: () -> Unit,
    onSave: (PluginDefinition) -> Unit,
    onDelete: (String) -> Unit,
    onRun: (PluginDefinition) -> Unit,
    onStop: (String) -> Unit,
) = Sized(Element.PLUGINS) {
    var selectedId by remember(plugins) { mutableStateOf(plugins.firstOrNull()?.id) }
    val selected = plugins.firstOrNull { it.id == selectedId }
    var name by remember(selected?.id) { mutableStateOf(selected?.name.orEmpty()) }
    var trigger by remember(selected?.id) { mutableStateOf(selected?.trigger ?: "manual") }
    var code by remember(selected?.id) { mutableStateOf(selected?.code.orEmpty()) }

    Text("插件脚本", style = MaterialTheme.typography.titleMedium)
    Text(
        "脚本在原生沙箱中运行，只能访问 ctx.* 和白名单 api.*；默认关闭的脚本不会监听事件。",
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = onAdd, shape = RectangleShape) { Text("新建") }
        OutlinedButton(onClick = onReset, shape = RectangleShape) { Text("恢复内置") }
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        plugins.forEach { plugin ->
            val active = plugin.id == selectedId
            FlowRow(modifier = Modifier.fillMaxWidth()) {
                Checkbox(
                    checked = plugin.enabled,
                    modifier = Modifier.semantics { contentDescription = "启用插件：${plugin.name}" },
                    onCheckedChange = {
                        onSave(plugin.copy(enabled = it))
                    },
                )
                TextButton(onClick = {
                    selectedId = plugin.id
                    name = plugin.name
                    trigger = plugin.trigger
                    code = plugin.code
                }) {
                    Text(
                        if (active) "▶ ${plugin.name} · ${plugin.trigger}"
                        else "${plugin.name} · ${plugin.trigger}",
                        color = if (active) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
                TextButton(onClick = { onRun(plugin) }) { Text("运行") }
                TextButton(onClick = { onStop(plugin.id) }) { Text("停止") }
                TextButton(onClick = {
                    onDelete(plugin.id)
                    if (selectedId == plugin.id) selectedId = plugins.firstOrNull { it.id != plugin.id }?.id
                }) { Text("删") }
            }
        }
    }
    if (selected != null) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth().drawerField(),
            singleLine = true,
            label = { Text("插件名称") },
        )
        TriggerPicker(trigger) { trigger = it }
        Sized(Element.SCRIPT) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                modifier = Modifier.fillMaxWidth().testTag("pluginCode").drawerField(),
                minLines = 8,
                maxLines = 16,
                label = { Text("脚本代码") },
                supportingText = { Text("支持 var/let、if、while、for、function、箭头函数和 await。") },
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = {
                    onSave(selected.copy(name = name.ifBlank { "未命名插件" }, trigger = trigger, code = code))
                },
                shape = RectangleShape,
            ) { Text("保存") }
            OutlinedButton(
                onClick = {
                    val next = selected.copy(
                        name = name.ifBlank { "未命名插件" },
                        trigger = trigger,
                        code = code,
                    )
                    onSave(next)
                    onRun(next)
                },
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
