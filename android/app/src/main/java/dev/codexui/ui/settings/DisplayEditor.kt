package dev.codexui.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import dev.codexui.ui.conversation.ConversationRow
import dev.codexui.ui.conversation.MessageRow
import dev.codexui.ui.conversation.ReplyRenderer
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
        Surface(Modifier.padding(12.dp).widthIn(max = 520.dp).fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回设置")
                    }
                    Text("显示与布局", style = MaterialTheme.typography.titleLarge)
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(scale.adaptive, { onChange(scale.copy(adaptive = it)) })
                        Text("自适应窗口 · 保留系统字号")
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(scale.linked, { onChange(scale.withLink(it)) })
                            Text("文字与控件联动")
                        }
                        if (!scale.linked) ScaleSlider("文字大小", "textScale", scale.text) {
                            onChange(scale.copy(text = it))
                        }
                    }
                    Text("局部比例 · 在全局基础上调整", style = MaterialTheme.typography.titleSmall)
                    Column {
                        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth().testTag("elementPicker")) {
                            Text("${selected.label}  ▾")
                        }
                        DropdownMenu(menu, onDismissRequest = { menu = false }, modifier = Modifier.heightIn(max = 320.dp)) {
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
private fun ScaleSlider(label: String, tag: String, value: Int, onChange: (Int) -> Unit) {
    Text("$label · $value%")
    Slider(
        value.toFloat(), { onChange(percent(it.roundToInt())) },
        valueRange = MIN_PERCENT.toFloat()..MAX_PERCENT.toFloat(),
        steps = (MAX_PERCENT - MIN_PERCENT) / STEP - 1,
        modifier = Modifier.testTag(tag),
    )
}

@Composable
private fun Preview(selected: Element) {
    Sized(selected) {
        Text("预览 · ${selected.label}", style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(vertical = 6.dp))
    }
    val renderer = remember { ReplyRenderer() }
    val outputs = remember { mutableStateMapOf<String, Boolean>() }
    var open by remember { mutableStateOf(false) }
    val question = remember { ConversationRow(StreamItem("u", "userMessage", "检查改动", completed = true)) }
    val sample = remember {
        ConversationRow(StreamItem("a", "agentMessage", "**已更新布局**。", completed = true), listOf(
            StreamItem("r", "reasoning", "检查边距", completed = true),
            StreamItem("c", "commandExecution", "demo", completed = true, output = "OK"),
            StreamItem("f", "fileChange", "Layout.kt", completed = true),
        ))
    }
    MessageRow(question, renderer, outputs)
    Column(Modifier.padding(top = 8.dp).testTag("replySample")) {
        MessageRow(sample, renderer, outputs, open) { open = !open }
    }
    Sized(Element.THREAD) { Text("历史会话 · 示例", Modifier.padding(8.dp)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Sized(Element.INPUT) { Text("输入消息", Modifier.weight(1f).padding(8.dp)) }
        Sized(Element.SEND) { Icon(Icons.Default.Send, null, Modifier.padding(8.dp)) }
    }
}
