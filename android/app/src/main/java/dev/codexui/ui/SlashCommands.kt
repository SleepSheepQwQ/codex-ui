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
    COMPACT("/compact", "压缩当前对话上下文（也可用 /compress）"),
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

// 识别与执行分开：上游新增命令不能自动获得 Android 动作或 RPC 权限。
private val handlers = SlashCommand.entries.associateBy { it.token } + mapOf(
    "/compress" to SlashCommand.COMPACT,
    "/comprss" to SlashCommand.COMPACT,
)
private val extendedGoal = Regex("/go+al")
private val cliSuggestions = CliSlashCatalog.inlineArguments.keys.filterNot {
    it in handlers || it.startsWith("/debug-") || it == "/rollout" || it == "/test-approval"
}.map { Completion(it, "终端命令，尚未接入", enabled = false) }

internal data class ParsedSlash(val token: String, val suffix: String) {
    val name = token.lowercase()
    val canonical = CliSlashCatalog.aliases[name] ?: if (extendedGoal.matches(name)) "/goal" else name
    val acceptsInlineArgs get() = CliSlashCatalog.inlineArguments[canonical]
    // CLI 的 /clean 表示清理后台终端，不能误调 Android 的 /stop 中断聊天。
    val handler get() = if (name in CliSlashCatalog.aliases) null else handlers[canonical]
}

// 不对原命令及其参数做 trim、拆词或重排。路径和显式转义始终按普通消息处理。
internal fun parseSlash(text: String): ParsedSlash? {
    val input = text.trimStart()
    if (!input.startsWith('/') || input.startsWith("//")) return null
    val token = input.takeWhile { !it.isWhitespace() }
    if ('/' in token.drop(1) || token == "/" && input.length > 1) return null
    return ParsedSlash(token, input.substring(token.length))
}

private fun ParsedSlash.unhandledHint(tiers: List<String>): String? {
    val detail = when {
        name == "/clean" -> "清理后台终端，不会中断聊天"
        name == "/approvals" -> "审批策略"
        canonical != name -> "$canonical 的终端别名"
        acceptsInlineArgs != null -> "终端命令"
        name.drop(1) in tiers -> "当前模型服务档位"
        else -> return null
    }
    return "本版本尚未接入 $name（$detail），不会发送给模型；输入 // 可发送原文"
}

private const val UNKNOWN_COMMAND = "未知命令，输入 // 可发送原文"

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
    val parsed = parseSlash(text) ?: return null
    val token = parsed.name
    val command = parsed.handler
    val suffix = parsed.suffix
    val unavailable = command?.unavailable(state)
    if (command == SlashCommand.GOAL) return goalMenu(suffix, unavailable)
    val tiers = state.models.firstOrNull { it.id == state.model }?.serviceTierNames.orEmpty()
    if (command == null) {
        parsed.unhandledHint(tiers)?.let { return CommandMenu(hint = it) }
    }
    val argument = suffix.trim()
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
    if (argument.isNotEmpty()) return CommandMenu(hint = when {
        command == null -> UNKNOWN_COMMAND
        parsed.acceptsInlineArgs == true -> "本版本尚未接入 $token 的行内参数，不会发送给模型"
        else -> "$token 不接受参数"
    })
    val choices = buildList<Completion> {
        handlers.forEach { (name, handler) ->
            if (!name.startsWith(token) || name == "/comprss" && name != token) return@forEach
            val reason = handler.unavailable(state)
            add(Completion(name + if (handler.takesValue) " " else "", reason ?: handler.description, reason == null))
        }
        if (command == null) {
            cliSuggestions.filterTo(this) { it.text.startsWith(token) }
            if (token != "/") CliSlashCatalog.aliases.forEach { (alias, target) ->
                if (alias.startsWith(token)) add(Completion(alias, "终端 $target 别名，尚未接入", false))
            }
            for (tier in tiers) {
                val name = "/$tier"
                if (name.startsWith(token) && name !in handlers && name !in CliSlashCatalog.inlineArguments &&
                    name !in CliSlashCatalog.aliases && !extendedGoal.matches(name)) {
                    add(Completion(name, "模型服务档位，尚未接入", false))
                }
            }
        }
    }
    return CommandMenu(
        choices,
        if (command != null && unavailable == null) CommandAction(command) else null,
        unavailable ?: if (choices.isEmpty()) UNKNOWN_COMMAND else null,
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
