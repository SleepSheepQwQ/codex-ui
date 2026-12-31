package dev.codexui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConversationState
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.touchHeight

@Composable
internal fun Composer(
    draft: TextFieldValue,
    state: ConversationState,
    drawerOpen: Boolean,
    onDraftChange: (TextFieldValue) -> Unit,
    onCommand: (CommandAction) -> Unit,
    onSend: () -> Unit,
) {
    val menu = commandMenu(draft.text, state)
    var dismissed by remember(draft.text) { mutableStateOf(false) }
    var selected by remember(draft.text) { mutableIntStateOf(0) }
    val shown = !dismissed && menu != null
    val action = menu?.action
    fun complete(choice: Completion) {
        onDraftChange(TextFieldValue(choice.text, TextRange(choice.text.length)))
    }
    BackHandler(shown && !drawerOpen) { dismissed = true }
    val keyboard = Modifier.onPreviewKeyEvent { event ->
        if (!shown || menu == null || event.type != KeyEventType.KeyDown || event.isShiftPressed ||
            event.isCtrlPressed || event.isAltPressed || event.isMetaPressed || draft.composition != null
        ) return@onPreviewKeyEvent false
        val choices = menu.choices
        when (event.key) {
            Key.Escape -> dismissed = true
            Key.DirectionDown -> selected = (selected + 1).coerceAtMost(choices.lastIndex.coerceAtLeast(0))
            Key.DirectionUp -> selected = (selected - 1).coerceAtLeast(0)
            Key.Tab -> choices.getOrNull(selected)?.let(::complete)
            Key.Enter, Key.NumPadEnter -> if (event.nativeKeyEvent.repeatCount == 0) {
                if (action != null && selected == 0) onCommand(action)
                else choices.getOrNull(selected)?.let(::complete)
            }
            else -> return@onPreviewKeyEvent false
        }
        true
    }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.imePadding()) {
        Column {
            // Measure the input first so the menu can't push it below the keyboard.
            if (shown && menu != null) {
                CommandSuggestions(menu, selected, ::complete, { dismissed = true },
                    Modifier.weight(1f, fill = false).heightIn(max = 220.dp))
            }
            Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.Bottom) {
                Sized(Element.INPUT) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        modifier = Modifier.weight(1f).testTag("composer").drawerField().touchHeight().then(keyboard),
                        minLines = 1,
                        maxLines = 4,
                        shape = RectangleShape,
                        placeholder = { Text(if (state.busy) "可插话；留空则中断" else "输入消息") },
                    )
                }
                Spacer(Modifier.width(8.dp))
                when {
                    menu != null -> AppIcon(Element.SEND, Icons.Default.Check, "执行命令", enabled = action != null) {
                        if (action != null) onCommand(action)
                    }
                    state.busy && draft.text.isBlank() -> AppIcon(
                        Element.SEND, Icons.Default.Stop, "中断",
                        enabled = state.ready && state.turnId != null && !state.resumeFailed, onClick = onSend,
                    )
                    else -> AppIcon(
                        Element.SEND, Icons.Default.Send, if (state.busy) "插话" else "发送",
                        enabled = state.canSend && draft.text.isNotBlank(), onClick = onSend,
                    )
                }
            }
        }
    }
}

@Composable
private fun CommandSuggestions(
    menu: CommandMenu,
    selected: Int,
    complete: (Completion) -> Unit,
    dismiss: () -> Unit,
    modifier: Modifier,
) {
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(selected, menu.choices) {
        if (selected in menu.choices.indices) list.scrollToItem(selected)
    }
    Column(modifier.fillMaxWidth().background(colors.surfaceContainer).testTag("commandMenu")) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(menu.hint ?: "点选补齐 · ✓ 执行", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "收起命令") }
        }
        LazyColumn(state = list, modifier = Modifier.testTag("commandList")) {
            itemsIndexed(menu.choices) { index, choice ->
                val label = choice.text.trimEnd()
                Row(
                    Modifier.fillMaxWidth().testTag("command:$label")
                        .background(if (index == selected) colors.surfaceVariant else colors.surfaceContainer)
                        .clickable(role = Role.Button, onClickLabel = "补齐") { complete(choice) }
                        .touchHeight().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(label, Modifier.weight(1.5f), style = MaterialTheme.typography.bodyMedium,
                        color = colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(choice.description, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = if (choice.enabled) colors.onSurfaceVariant else colors.error)
                }
            }
        }
    }
}

@Composable
internal fun CommandDialog(command: SlashCommand, state: ConversationState, connection: String, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = {
            DisableDialogWindowAnimation()
            Text(if (command == SlashCommand.HELP) "斜杠命令" else "会话状态")
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (command == SlashCommand.HELP) {
                    Text("点选或 Tab 补齐，按 ✓ 执行。发送以 / 开头的原文时，开头多写一个 /。")
                    SlashCommand.entries.forEach { Text("${it.token}　${it.description}") }
                } else {
                    Text("连接：$connection")
                    Text("模型：${state.model ?: "服务端默认"}")
                    Text("推理强度：${state.effort ?: "服务端默认"}")
                    Text("会话：${state.threadId ?: "未创建"}")
                    UsageSummary(state)
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } },
    )
}
