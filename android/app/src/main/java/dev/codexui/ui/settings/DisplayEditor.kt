package dev.codexui.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.codexui.domain.StreamItem
import dev.codexui.ui.DisableDialogWindowAnimation
import dev.codexui.ui.InstantDropdownMenu
import dev.codexui.ui.controls.Button
import dev.codexui.ui.controls.Checkbox
import dev.codexui.ui.controls.DropdownMenuItem
import dev.codexui.ui.controls.OutlinedButton
import dev.codexui.ui.controls.TextButton
import dev.codexui.ui.conversation.ActivityStrip
import dev.codexui.ui.conversation.ConversationRow
import kotlin.math.roundToInt

@Composable
internal fun DisplayEditor(
    scale: DisplayScale,
    onChange: (DisplayScale) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    var selected by remember { mutableStateOf(Element.REPLY) }
    var menu by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DisableDialogWindowAnimation()
        Surface(Modifier.padding(12.dp).widthIn(max = 520.dp).fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Text("显示与布局", style = MaterialTheme.typography.titleLarge)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("markdownToggle")
                            .toggleable(scale.renderMarkdown, role = Role.Switch) {
                                onChange(scale.copy(renderMarkdown = it))
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(scale.renderMarkdown, onCheckedChange = null)
                        Text(if (scale.renderMarkdown) "Codex 回复 · 渲染 Markdown" else "Codex 回复 · 显示原文")
                    }
                    CheckSetting("自适应窗口 · 保留系统字号", scale.adaptive) {
                        onChange(scale.copy(adaptive = it))
                    }
                    if (!scale.adaptive) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            for ((label, value) in listOf("紧凑" to 85, "标准" to 100, "宽松" to 115)) {
                                TextButton(onClick = { onChange(scale.withLink(true).withControls(value)) }) {
                                    Text(label)
                                }
                            }
                        }
                        ScaleSlider(if (scale.linked) "全局比例" else "界面元素大小", "globalScale", scale.controls) {
                            onChange(scale.withControls(it))
                        }
                        CheckSetting("文字与控件联动", scale.linked) { onChange(scale.withLink(it)) }
                        if (!scale.linked) ScaleSlider("文字大小", "textScale", scale.text) {
                            onChange(scale.copy(text = it))
                        }
                    }
                    Text("局部比例 · 在全局基础上调整", style = MaterialTheme.typography.titleSmall)
                    Column {
                        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth().testTag("elementPicker")) {
                            Text("${selected.label}  ▾")
                        }
                        InstantDropdownMenu(
                            menu,
                            onDismissRequest = { menu = false },
                            modifier = Modifier.heightIn(max = 320.dp),
                        ) {
                            Element.values().forEach { element ->
                                DropdownMenuItem(
                                    text = { Text("${element.label} · ${scale.local(element)}%") },
                                    onClick = { selected = element; menu = false },
                                )
                            }
                        }
                    }
                    ScaleSlider("局部比例", "localScale", scale.local(selected)) {
                        onChange(scale.withLocal(selected, it))
                    }
                    TextButton(onClick = { onChange(scale.withLocal(selected, 100)) }) { Text("还原此项") }
                    DisplayLayout(scale) { Preview(selected) }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onChange(DisplayScale()) }, modifier = Modifier.weight(1f)) { Text("全部还原") }
                    TextButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("取消") }
                    Button(onClick = onSave, modifier = Modifier.weight(1f).testTag("saveScale")) { Text("保存") }
                }
            }
        }
    }
}

@Composable
private fun CheckSetting(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScaleSlider(label: String, tag: String, value: Int, onChange: (Int) -> Unit) {
    Text("$label · $value%")
    val source = remember { MutableInteractionSource() }
    Slider(
        value.toFloat(), { onChange(percent(it.roundToInt())) },
        valueRange = MIN_PERCENT.toFloat()..MAX_PERCENT.toFloat(),
        steps = (MAX_PERCENT - MIN_PERCENT) / STEP - 1,
        modifier = Modifier.testTag(tag),
        interactionSource = source,
        thumb = {
            val pressed by source.collectIsPressedAsState()
            val dragged by source.collectIsDraggedAsState()
            val focused by source.collectIsFocusedAsState()
            val colors = MaterialTheme.colorScheme
            val color = if (pressed || dragged || focused) colors.secondary else colors.primary
            Box(Modifier.size(6.dp, 40.dp).testTag("$tag:thumb").background(color))
        },
    )
}

@Composable
private fun Preview(selected: Element) {
    val colors = MaterialTheme.colorScheme
    Sized(selected) {
        Text("预览 · ${selected.label}", style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(vertical = 6.dp))
    }
    Sized(Element.USER) {
        Surface(Modifier.fillMaxWidth(), color = colors.secondaryContainer) {
            Text("检查改动", Modifier.padding(8.dp))
        }
    }
    Sized(Element.REPLY) {
        Surface(Modifier.fillMaxWidth(), color = colors.primaryContainer) {
            Text("Codex · 已更新布局。", Modifier.padding(8.dp).testTag("replySample"))
        }
    }
    val sample = remember {
        ConversationRow(null, listOf("reasoning", "commandExecution", "fileChange").map {
            StreamItem(it, it, completed = true)
        })
    }
    ActivityStrip(sample, false, onToggle = {})
    Sized(Element.THREAD) { Text("历史会话 · 示例", Modifier.padding(8.dp)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Sized(Element.INPUT) { Text("输入消息", Modifier.weight(1f).padding(8.dp)) }
        Sized(Element.SEND) { Icon(Icons.Default.Send, null, Modifier.padding(8.dp)) }
    }
}
