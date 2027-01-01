package dev.codexui.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.codexui.tasks.NativeTask
import dev.codexui.tasks.NativeTaskSnapshot
import dev.codexui.tasks.TaskBoardClient
import dev.codexui.tasks.TaskBoardClientException
import dev.codexui.ui.InstantAlertDialog
import dev.codexui.ui.controls.OutlinedTextField
import dev.codexui.ui.controls.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 独立手动任务页；不读取聊天连接、不派发代理，也不持久化任务快照。 */
@Composable
internal fun TaskBoardPage(client: TaskBoardClient = remember { TaskBoardClient() }) {
    var endpoint by rememberSaveable { mutableStateOf("http://127.0.0.1:8787") }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf<NativeTaskSnapshot?>(null) }
    var needsRead by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("尚未读取。请确认独立 HTTP 任务服务地址，再点击“读取任务”。") }
    var pendingPauseId by remember { mutableStateOf<String?>(null) }
    var generation by remember { mutableStateOf(0L) }
    var requestJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    // rememberCoroutineScope 也会随页面离开而取消；代次校验另外阻止迟到响应回写。
    DisposableEffect(client) {
        onDispose {
            generation++
            requestJob?.cancel()
        }
    }

    fun cancelRequest(message: String) {
        generation++
        requestJob?.cancel()
        requestJob = null
        busy = false
        needsRead = true
        pendingPauseId = null
        status = message
    }

    fun request(command: String? = null, taskId: String? = null) {
        if (busy || (command != null && (needsRead || snapshot == null))) return
        val requestEndpoint = endpoint
        val expectedRevision = snapshot?.revision
        val requestGeneration = ++generation
        pendingPauseId = null
        busy = true
        needsRead = true
        status = if (command == null) "正在读取任务…" else "正在保存记录；不会中断或启动真实工人…"
        requestJob = scope.launch {
            try {
                val result = when (command) {
                    null -> client.read(requestEndpoint)
                    "pause" -> client.pause(requestEndpoint, requireNotNull(taskId), requireNotNull(expectedRevision))
                    "resume" -> client.resume(requestEndpoint, requireNotNull(taskId), requireNotNull(expectedRevision))
                    else -> error("不支持的任务页操作")
                }
                currentCoroutineContext().ensureActive()
                if (generation == requestGeneration && endpoint == requestEndpoint) {
                    snapshot = result
                    needsRead = false
                    if (result.tasks.none { it.id == selectedId }) selectedId = null
                    status = when (command) {
                        "pause" -> "暂停记录已保存；真实工人未被中断。版本 ${result.revision}。"
                        "resume" -> "已恢复到待核对；本页不会释放领取权或自动派发。版本 ${result.revision}。"
                        else -> "已读取版本 ${result.revision}；没有自动派发任务。"
                    }
                }
            } catch (failure: CancellationException) {
                if (generation == requestGeneration && endpoint == requestEndpoint) {
                    needsRead = true
                    status = "请求已取消，写入结果可能已提交；请先读取任务核对，不要直接重复。"
                }
                throw failure
            } catch (failure: Exception) {
                if (generation == requestGeneration && endpoint == requestEndpoint) {
                    needsRead = true
                    val detail = if (failure is TaskBoardClientException) failure.message else "任务服务请求失败"
                    status = "$detail。请先读取任务核对；写入结果可能已提交，不要直接重复。"
                }
            } finally {
                if (generation == requestGeneration && endpoint == requestEndpoint) {
                    busy = false
                    requestJob = null
                }
            }
        }
    }

    val selected = snapshot?.tasks?.firstOrNull { it.id == selectedId }
    val writable = !busy && !needsRead && snapshot != null
    val visible = snapshot?.tasks.orEmpty().filter { (it.status == "archived") == showArchived }

    Column(
        Modifier.fillMaxSize().testTag("taskBoardPage")
            .verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("手动任务栏", style = MaterialTheme.typography.titleLarge)
        Text("本页只读取和修改人工任务记录，不启动代理、不请求模型、不自动跳转会话。")
        OutlinedTextField(
            value = endpoint,
            onValueChange = { next ->
                if (next != endpoint) {
                    cancelRequest("服务地址已修改，旧快照已清除。取消前的写入可能已提交，请核对原服务并重新读取当前服务。")
                    endpoint = next
                    snapshot = null
                    selectedId = null
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardEndpoint"),
            label = { Text("独立 HTTP 任务服务地址") },
            supportingText = { Text("仅填 http://127.0.0.1:端口，不含路径。不会沿用或转换聊天 WebSocket 地址。") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        TextButton(
            onClick = { request() },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardRead"),
        ) { Text("读取任务") }
        if (busy) {
            TextButton(
                onClick = { cancelRequest("请求已取消，写入结果可能已提交；必须先读取任务核对才能再次修改。") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardCancel"),
            ) { Text("取消本次请求") }
        }
        Text(status, modifier = Modifier.testTag("taskBoardStatus"))
        if (snapshot != null && needsRead) {
            Text("以下为旧快照，仅供查看；重新读取成功前，暂停和恢复均不可用。")
        }
        Text("完整发布、领取、汇报、提交和独立验收，请在同一任务服务的 /tasks.html 页面手动操作。")
        TextButton(
            onClick = { showArchived = !showArchived; selectedId = null; pendingPauseId = null },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardArchiveToggle"),
        ) { Text(if (showArchived) "查看活动任务" else "查看已验收归档") }
        Text(if (showArchived) "已验收归档" else "活动任务", style = MaterialTheme.typography.titleMedium)
        if (snapshot != null && visible.isEmpty()) Text(if (showArchived) "暂无已验收归档。" else "暂无活动任务。")
        visible.forEach { item ->
            TextButton(
                onClick = { selectedId = item.id; pendingPauseId = null },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardRow:${item.id}"),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Text("${if (selectedId == item.id) "已选择 · " else ""}${item.id} · ${item.title}")
                    Text("${taskStatus(item.status)} · ${item.progress}% · 拆解深度 ${item.depth}")
                }
            }
        }
        if (selected != null) {
            TaskDetails(selected)
            Text("暂停只撤销任务栏的记录写入权，不会中断真实工人。恢复仅转为待核对，不会重新领取。")
            TextButton(
                onClick = { pendingPauseId = selected.id },
                enabled = writable && selected.status !in setOf("paused", "archived", "rework_exhausted"),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardPause"),
            ) { Text("暂停记录…") }
            TextButton(
                onClick = { request("resume", selected.id) },
                enabled = writable && selected.status == "paused",
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("taskBoardResume"),
            ) { Text("恢复到待核对") }
            if (selected.status == "needs_reconcile") {
                Text("请先在外部确认旧执行者已停止并核对工作区，再到网页人工完成核对。本页不提供核对释放。")
            }
        }
    }

    pendingPauseId?.let { id ->
        InstantAlertDialog(
            onDismissRequest = { pendingPauseId = null },
            title = { Text("确认暂停任务记录？") },
            text = { Text("任务 $id：只撤销记录写入权，不会停止真实工人或中断会话。恢复后仍需在外部核实旧执行者和工作区。") },
            confirmButton = {
                TextButton(
                    onClick = { pendingPauseId = null; request("pause", id) },
                    enabled = writable && snapshot?.tasks?.any { it.id == id } == true,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("taskBoardConfirmPause"),
                ) { Text("确认只暂停记录") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPauseId = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
            },
        )
    }
}

@Composable
private fun TaskDetails(task: NativeTask) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth().testTag("taskBoardDetails"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${task.id} · ${task.title}", style = MaterialTheme.typography.titleMedium)
            Text("状态：${taskStatus(task.status)} · 进度 ${task.progress}%")
            Text("父任务：${task.parentId ?: "无"}")
            Text("工人标识：${task.agentId ?: "无"}")
            Text("会话标识：${task.sessionId ?: "无"}（只显示文字，不自动跳转）")
            Text("原始要求", style = MaterialTheme.typography.titleSmall)
            Text(task.requirements)
            Text("验收清单", style = MaterialTheme.typography.titleSmall)
            task.acceptance.forEachIndexed { index, item -> Text("${index + 1}. $item") }
        }
    }
}

private fun taskStatus(status: String): String = when (status) {
    "ready" -> "待领取"
    "claimed" -> "已领取"
    "pending_review" -> "待验收"
    "archived" -> "已归档"
    "paused" -> "已暂停"
    "needs_reconcile" -> "待核对"
    "rework_exhausted" -> "返工次数已用尽"
    else -> "未知状态（$status）"
}
