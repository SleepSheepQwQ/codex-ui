package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState

// Local composer actions only; none of these names are RPC methods or shell commands.
internal enum class SlashCommand(val token: String, val description: String) {
    MODEL("/model", "切换模型"),
    EFFORT("/effort", "调整推理强度"),
    NEW("/new", "新建对话"),
    RESUME("/resume", "打开对话列表"),
    STOP("/stop", "中断当前回合"),
    STATUS("/status", "查看当前会话与用量"),
    SETTINGS("/settings", "打开设置"),
    DISPLAY("/display", "显示与布局"),
    PLUGINS("/plugins", "管理插件"),
    CONNECT("/connect", "打开连接管理"),
    DEMO("/demo", "离线体验"),
    GOAL("/goal", "查看或设置当前对话目标"),
    COMPACT("/compact", "压缩当前对话上下文"),
    FORK("/fork", "分叉当前对话"),
    AGENTS("/agents", "打开会话列表查看代理"),
    SUBAGENTS("/subagents", "打开会话列表查看代理"),
    TASKS("/tasks", "打开任务栏"),
    HELP("/help", "查看全部命令"),
    ;

    val takesValue get() = this == MODEL || this == EFFORT || this == GOAL

    fun unavailable(state: ConversationState): String? = when (this) {
        NEW, RESUME, STOP, MODEL, EFFORT -> when {
            state.connection != ConnectionStatus.CONNECTED -> "请先连接后端"
            this == RESUME && !state.batchRunning -> null
            !state.ready -> "请等待当前操作完成"
            this == STOP && (!state.busy || state.turnId == null || state.threadId == null || state.resumeFailed) ->
                "没有可中断的回合"
            this == NEW && state.busy -> "请先结束当前回合"
            this == NEW && (state.pendingChoice || state.deliveryUncertain) -> "请先核对当前会话"
            this == MODEL && state.models.isEmpty() -> "暂无可用模型"
            this == EFFORT && state.currentEfforts().isEmpty() -> "当前模型无可选推理强度"
            else -> null
        }
        GOAL, COMPACT, FORK -> when {
            state.connection != ConnectionStatus.CONNECTED -> "请先连接后端"
            !state.ready -> "请等待当前操作完成"
            state.threadId.isNullOrBlank() -> "请先创建或打开已保存的对话"
            state.resumeFailed || state.deliveryUncertain -> "请先核对当前会话"
            this == COMPACT && state.busy -> "请先结束当前回合"
            this == COMPACT && state.pendingChoice -> "请先核对当前会话"
            else -> null
        }
        AGENTS, SUBAGENTS -> when {
            state.connection != ConnectionStatus.CONNECTED -> "请先连接后端"
            state.batchRunning -> "请等待当前操作完成"
            else -> null
        }
        DEMO -> if (state.canDemo) null else "仅未连接且无会话时可用"
        else -> null
    }
}

internal val ConversationState.canDemo: Boolean
    get() = (connection == ConnectionStatus.DISCONNECTED || connection == ConnectionStatus.ERROR) &&
        threadId == null && !deliveryUncertain

private fun ConversationState.currentEfforts() =
    models.firstOrNull { it.id == model }?.supportedEfforts.orEmpty()

internal data class Completion(val text: String, val description: String, val enabled: Boolean = true)
internal enum class GoalOperation { GET, SET, CLEAR, PAUSE, RESUME }
internal data class CommandAction(
    val command: SlashCommand,
    val argument: String = "",
    val goalOperation: GoalOperation? = null,
)
internal data class CommandMenu(
    val choices: List<Completion> = emptyList(),
    val action: CommandAction? = null,
    val hint: String? = null,
)

private val knownUnsupportedCommands = mapOf(
    "/review" to "代码审查",
    "/permissions" to "权限管理",
    "/approvals" to "审批策略",
    "/mcp" to "MCP 管理",
    "/skills" to "技能管理",
)

private fun unsupportedCommandHint(token: String): String =
    knownUnsupportedCommands[token.lowercase()]?.let {
        "本版本尚未接入 ${token.lowercase()}（$it），不会发送给模型；输入 // 可发送原文"
    } ?: "未知命令，输入 // 可发送原文"

// Keep this independent of Compose so editing/IME boundaries can be tested on the JVM.
internal fun canCompleteCommand(
    textLength: Int,
    selectionStart: Int,
    selectionEnd: Int,
    hasComposition: Boolean,
): Boolean = !hasComposition && selectionStart == textLength && selectionEnd == textLength

internal fun commandCompletionText(draft: String, completion: String): String =
    draft.takeWhile { it.isWhitespace() } + completion

// A null menu means ordinary text. Never treat an unrecognized command as a prompt.
internal fun commandMenu(text: String, state: ConversationState): CommandMenu? {
    val input = text.trimStart()
    if (!input.startsWith('/') || input.startsWith("//")) return null
    val token = input.takeWhile { !it.isWhitespace() }
    // Slash-containing tokens are paths, not commands. Keep the existing "/ text"
    // escape hatch, but do not let a newline turn an unknown command into a prompt.
    if ('/' in token.drop(1) || token == "/" && input.length > 1) return null
    val command = SlashCommand.entries.firstOrNull { it.token.equals(token, ignoreCase = true) }
    val suffix = input.substring(token.length)
    val argument = suffix.trim()
    val unavailable = command?.unavailable(state)
    if (command == SlashCommand.GOAL) return goalMenu(suffix, unavailable)
    if (command != null && command.takesValue && suffix.isNotEmpty()) {
        if (unavailable != null) return CommandMenu(hint = unavailable)
        val prefix = command.token + " "
        val choices = if (command == SlashCommand.MODEL) {
            state.models.filter {
                it.id.startsWith(argument, ignoreCase = true) || it.displayName.startsWith(argument, ignoreCase = true)
            }.map {
                Completion(prefix + it.id, if (it.id == state.model) "当前模型" else it.displayName.takeUnless { n -> n == it.id } ?: "切换模型")
            }
        } else {
            state.currentEfforts().filter { it.startsWith(argument, ignoreCase = true) }.map {
                Completion(prefix + it, if (it == state.effort) "当前强度" else "切换强度")
            }
        }
        val exact = if (argument.isEmpty()) null else
            choices.firstOrNull { it.text.equals(prefix + argument, ignoreCase = true) }
                ?.text
                ?.removePrefix(prefix)
        return CommandMenu(
            choices,
            exact?.let { CommandAction(command, it) },
            if (choices.isEmpty()) "没有匹配的选项" else null)
    }
    if (argument.isNotEmpty()) return CommandMenu(hint = if (command != null) "${command.token} 不接受参数" else unsupportedCommandHint(token))
    val choices = SlashCommand.entries.filter { it.token.startsWith(token, ignoreCase = true) }.map {
        val reason = it.unavailable(state)
        Completion(it.token + if (it.takesValue) " " else "", reason ?: it.description, reason == null)
    }
    return CommandMenu(
        choices,
        if (command != null && unavailable == null) CommandAction(command) else null,
        unavailable ?: if (choices.isEmpty()) unsupportedCommandHint(token) else null,
    )
}

private fun goalMenu(suffix: String, unavailable: String?): CommandMenu {
    if (unavailable != null) return CommandMenu(hint = unavailable)
    val argument = suffix.trim()
    val firstWord = argument.takeWhile { !it.isWhitespace() }.lowercase()
    if (firstWord in setOf("clear", "pause", "resume") && firstWord != argument.lowercase()) {
        return CommandMenu(hint = "/goal $firstWord 不接受参数；设置目标请直接使用 /goal 新目标")
    }
    val operation = when (argument.lowercase()) {
        "" -> GoalOperation.GET
        "clear" -> GoalOperation.CLEAR
        "pause" -> GoalOperation.PAUSE
        "resume" -> GoalOperation.RESUME
        else -> GoalOperation.SET
    }
    // There is no local goal editor. Do not silently set a goal named "edit".
    if (firstWord == "edit") {
        return CommandMenu(hint = "暂不支持目标编辑界面，请使用 /goal 新目标")
    }
    // Consume only the command separator, preserving the objective itself,
    // including indentation, trailing spaces and original line endings.
    val objective = if (operation == GoalOperation.SET) {
        suffix.drop(if (suffix.startsWith("\r\n")) 2 else 1)
    } else ""
    return CommandMenu(action = CommandAction(SlashCommand.GOAL, objective, operation))
}

internal fun messageText(draft: String): String {
    val start = draft.indexOfFirst { !it.isWhitespace() }
    return if (start >= 0 && draft.startsWith("//", start)) draft.removeRange(start, start + 1) else draft
}
