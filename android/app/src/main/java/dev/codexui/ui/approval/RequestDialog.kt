package dev.codexui.ui.approval

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.codexui.domain.COMMAND_APPROVAL
import dev.codexui.domain.FILE_APPROVAL
import dev.codexui.domain.Question
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.answerResult
import dev.codexui.domain.approvalMethods
import dev.codexui.domain.blocking
import dev.codexui.domain.canApprove
import dev.codexui.domain.questions
import dev.codexui.domain.text
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.DisableDialogWindowAnimation
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
fun RequestDialog(
    requests: List<ServerRequest>,
    onDecision: (ServerRequest, Boolean) -> Unit,
    onAnswer: (ServerRequest, Map<String, String>) -> Unit,
    currentThreadId: String?,
) {
    val first = requests.firstOrNull() ?: return
    var selected by remember(first.id) { mutableStateOf<JsonPrimitive?>(null) }
    val request = requests.firstOrNull { it.id == selected } ?: first
    RequestDetails(
        request, requests.size, currentThreadId,
        initiallyOpen = request.blocking || request.id == selected,
        onNext = { selected = requests[(requests.indexOf(request) + 1) % requests.size].id },
        onDecision = { onDecision(request, it) },
        onAnswer = { onAnswer(request, it) },
    )
}

@Composable
private fun RequestDetails(
    request: ServerRequest,
    count: Int,
    currentThreadId: String?,
    initiallyOpen: Boolean,
    onNext: () -> Unit,
    onDecision: (Boolean) -> Unit,
    onAnswer: (Map<String, String>) -> Unit,
) = Sized(Element.APPROVAL) { key(request) {
    val questions = remember { request.questions() }
    val approval = request.method in approvalMethods
    var open by remember { mutableStateOf(initiallyOpen) }
    val title = when (request.method) {
        COMMAND_APPROVAL -> "命令审批"
        FILE_APPROVAL -> "文件变更审批"
        else -> "工具提问"
    }
    if (!open) {
        TextButton(onClick = { open = true }) { Text("$title · $count 项待处理") }
    } else {
        // Never put answers (including isSecret) into saved state or event logs.
        val answers = remember { mutableStateMapOf<String, String>() }
        AlertDialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(
                securePolicy = if (questions.any { it.secret }) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            ),
            shape = RectangleShape,
            title = {
                DisableDialogWindowAnimation()
                Text("$title · $count 项待处理")
            },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val thread = request.params.text("threadId")
                    if (thread != currentThreadId) Notice("来自其他会话", NoticeTone.WARNING)
                    Text("会话：$thread", style = MaterialTheme.typography.bodySmall)
                    Text("回合：${request.params.text("turnId")}", style = MaterialTheme.typography.bodySmall)
                    if (count > 1) TextButton(onClick = onNext) { Text("查看下一项") }
                    if (approval) ApprovalDetails(request)
                    questions.forEach { q ->
                        key(q.id) {
                            AnswerField(q, answers[q.id].orEmpty()) { answers[q.id] = it }
                        }
                    }
                }
            },
            confirmButton = {
                when {
                    approval -> TextButton(onClick = { onDecision(true) }, enabled = request.canApprove) {
                        Text("仅允许这一次")
                    }
                    questions.isNotEmpty() -> TextButton(
                        onClick = { onAnswer(answers.toMap()) },
                        enabled = request.answerResult(answers) != null,
                    ) { Text("提交") }
                    else -> Unit
                }
            },
            dismissButton = {
                if (approval) TextButton(onClick = { onDecision(false) }) { Text("拒绝") }
                else TextButton(onClick = { open = false }) { Text("稍后") }
            },
        )
    }
} }

@Composable
private fun ApprovalDetails(request: ServerRequest) {
    val params = request.params
    params.text("reason")?.let { Text("原因：$it") }
    if (request.method == COMMAND_APPROVAL) {
        params.text("environmentId")?.let { Text("环境：$it") }
        Text("工作目录：${params.text("cwd") ?: "未提供"}")
        (params["networkApprovalContext"] as? JsonObject)?.let {
            Text("网络访问：${it.text("protocol")} · ${it.text("host")}")
        }
        if (params.text("kind") == "writeStdin") {
            Text("请求向已有终端写入内容，本版仅支持拒绝。")
        } else {
            Text(params.text("command") ?: "未提供命令", fontFamily = FontFamily.Monospace)
        }
    } else {
        params.text("grantRoot")?.let { Text("请求扩大写入范围：$it") }
        if (request.changes.isEmpty()) Text("尚未收到可核对的文件变更。")
        request.changes.forEach { edit ->
            Text("${edit.action}：${edit.path}", style = MaterialTheme.typography.titleSmall)
            edit.target?.let { Text("移动到：$it") }
            if (edit.diff.isNotEmpty()) {
                Text(edit.diff, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (!request.canApprove) {
        Notice("操作详情不完整或超出单次授权范围，无法允许。", NoticeTone.ERROR)
    }
}

@Composable
private fun AnswerField(question: Question, value: String, onChange: (String) -> Unit) {
    question.header?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
    Text(question.text)
    question.options.forEach { (label, description) ->
        OutlinedButton(
            onClick = { onChange(label) },
            shape = RectangleShape,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(listOfNotNull(if (value == label) "✓ $label" else label, description).joinToString("\n"))
        }
    }
    if (question.allowText) Sized(Element.ANSWER) {
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            label = { Text(if (question.options.isEmpty()) "回答" else "其他回答") },
            modifier = Modifier.fillMaxWidth().testTag("answer:${question.id}"),
            singleLine = question.secret,
            keyboardOptions = if (question.secret) KeyboardOptions(keyboardType = KeyboardType.Password)
                else KeyboardOptions.Default,
            visualTransformation = if (question.secret) PasswordVisualTransformation()
                else VisualTransformation.None,
        )
    }
}
