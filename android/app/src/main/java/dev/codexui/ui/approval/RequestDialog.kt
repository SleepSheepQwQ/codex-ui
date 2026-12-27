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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.codexui.domain.Question
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.answerResult
import dev.codexui.domain.approvalMethods
import dev.codexui.domain.questions
import dev.codexui.domain.string

@Composable
fun RequestDialog(
    request: ServerRequest,
    count: Int,
    onDecision: (Boolean) -> Unit,
    onAnswer: (Map<String, String>) -> Unit,
    onUnsupported: () -> Unit,
) = key(request) {
    var open by remember { mutableStateOf(true) }
    val questions = remember { request.questions() }
    val approval = request.method in approvalMethods
    val title = when {
        questions.isNotEmpty() -> "需要回答"
        approval -> "需要审批"
        else -> "暂不支持此请求"
    }
    if (!open) {
        TextButton(onClick = { open = true }) { Text("$title · $count 项待处理") }
    } else {
        // Never put answers (including isSecret) into saved state or event logs.
        val answers = remember { mutableStateMapOf<String, String>() }
        AlertDialog(
            onDismissRequest = { open = false },
            shape = RectangleShape,
            title = { Text("$title · $count 项待处理") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    request.params.string("threadId")?.let { Text("会话：$it") }
                    if (questions.isEmpty()) Text(request.method)
                    if (approval) Text(request.params.toString())
                    questions.forEach { q ->
                        key(q.id) {
                            AnswerField(q, answers[q.id].orEmpty()) { answers[q.id] = it }
                        }
                    }
                }
            },
            confirmButton = {
                when {
                    approval -> TextButton(onClick = { onDecision(true) }) { Text("允许") }
                    questions.isNotEmpty() -> TextButton(
                        onClick = { onAnswer(answers.toMap()) },
                        enabled = request.answerResult(answers) != null,
                    ) { Text("提交") }
                    else -> TextButton(onClick = onUnsupported) { Text("拒绝请求") }
                }
            },
            dismissButton = {
                if (approval) TextButton(onClick = { onDecision(false) }) { Text("拒绝") }
                else TextButton(onClick = { open = false }) { Text("稍后") }
            },
        )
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
    if (question.allowText) {
        OutlinedTextField(
            value = if (value in question.options) "" else value,
            onValueChange = onChange,
            label = { Text(if (question.options.isEmpty()) "回答" else "其他回答") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = question.secret,
            keyboardOptions = if (question.secret) KeyboardOptions(keyboardType = KeyboardType.Password)
                else KeyboardOptions.Default,
            visualTransformation = if (question.secret) PasswordVisualTransformation()
                else VisualTransformation.None,
        )
    }
}
