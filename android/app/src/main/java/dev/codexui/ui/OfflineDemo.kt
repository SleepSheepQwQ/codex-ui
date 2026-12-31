package dev.codexui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConversationState
import dev.codexui.ui.controls.Button
import dev.codexui.ui.controls.IconButton
import dev.codexui.ui.controls.OutlinedButton
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.DemoConversation
import dev.codexui.ui.conversation.DemoHistory
import dev.codexui.ui.conversation.rememberConversationReadingState
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfflineDemo(openDisplay: () -> Unit, exit: () -> Unit) {
    var frame by rememberSaveable { mutableIntStateOf(0) }
    var paused by rememberSaveable { mutableStateOf(false) }
    var interrupted by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    val state = remember(frame, interrupted) { DemoConversation.snapshot(frame, interrupted) }
    val reading = rememberConversationReadingState(state)
    LaunchedEffect(frame, paused, interrupted) {
        if (!paused && state.busy) {
            delay(DemoConversation.delayMillis(frame))
            if (!paused && !interrupted) frame++
        }
    }
    if (history) {
        SampleList(state, openDisplay) { history = false }
        return
    }
    BackHandler(onBack = exit)
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("离线体验", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = exit) { Icon(Icons.Default.Close, "退出体验") }
                },
                actions = {
                    IconButton(onClick = { history = true }) { Icon(Icons.Default.List, "示例列表") }
                    IconButton(onClick = openDisplay) { Icon(Icons.Default.Settings, "显示与布局") }
                },
            )
        },
        bottomBar = {
            Column {
                LinearProgressIndicator(
                    progress = { frame.toFloat() / DemoConversation.lastFrame },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { if (state.busy) interrupted = true else exit() },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (state.busy) "中断" else "返回对话") }
                    Button(
                        onClick = {
                            if (state.busy) paused = !paused
                            else {
                                frame = 0
                                interrupted = false
                                paused = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (!state.busy) "重新播放" else if (paused) "继续" else "暂停") }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            Notice("模拟对话，不会联网或执行命令。点开过程条可查看输出。", NoticeTone.INFO,
                Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            Conversation(state, reading = reading)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SampleList(playback: ConversationState, openDisplay: () -> Unit, close: () -> Unit) {
    val current by rememberUpdatedState(playback)
    val list = remember {
        HistoryState.from(ConversationState(
            newThreads = DemoHistory.pending, threads = DemoHistory.ready, threadId = DemoConversation.threadId,
        )).copy(ready = true)
    }
    val checked = remember { mutableStateOf(emptySet<String>()) }
    val selecting = checked.value.isNotEmpty()
    val back = { if (selecting) checked.value = emptySet() else close() }
    BackHandler(onBack = back)
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("示例列表", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = back) { Icon(Icons.Default.Close, if (selecting) "退出多选" else "返回回放") }
                },
                actions = { IconButton(onClick = openDisplay) { Icon(Icons.Default.Settings, "显示与布局") } },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            Notice("本地示例。点标题预览，长按多选。", NoticeTone.INFO,
                Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            ThreadList(
                state = list.copy(checkedThreads = checked.value),
                onCheck = remember { { ids -> checked.value = ids } },
                onPreview = remember { { row, show -> show(Result.success(DemoHistory.preview(row, current))) } },
            )
        }
    }
}
