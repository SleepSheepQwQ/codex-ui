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
    HELP("/help", "查看全部命令"),
    ;

    val takesValue get() = this == MODEL || this == EFFORT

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
internal data class CommandAction(val command: SlashCommand, val argument: String = "")
internal data class CommandMenu(
    val choices: List<Completion> = emptyList(),
    val action: CommandAction? = null,
    val hint: String? = null,
)

// A null menu means ordinary text. Never treat an unrecognized command as a prompt.
internal fun commandMenu(text: String, state: ConversationState): CommandMenu? {
    if (!text.startsWith('/') || text.startsWith("//") || '\n' in text || '\r' in text) return null
    val token = text.takeWhile { !it.isWhitespace() }
    if ('/' in token.drop(1) || token == "/" && text.length > 1) return null
    val command = SlashCommand.entries.firstOrNull { it.token.equals(token, ignoreCase = true) }
    val argument = text.substring(token.length).trim()
    val unavailable = command?.unavailable(state)
    if (command != null && command.takesValue && text.length > token.length) {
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
    if (argument.isNotEmpty()) return CommandMenu(hint = if (command != null) "${command.token} 不接受参数" else "未知命令")
    val choices = SlashCommand.entries.filter { it.token.startsWith(token, ignoreCase = true) }.map {
        val reason = it.unavailable(state)
        Completion(it.token + if (it.takesValue) " " else "", reason ?: it.description, reason == null)
    }
    return CommandMenu(
        choices,
        if (command != null && unavailable == null) CommandAction(command) else null,
        unavailable ?: if (choices.isEmpty()) "未知命令，输入 // 可发送原文" else null,
    )
}

internal fun messageText(draft: String): String = if (draft.startsWith("//")) draft.drop(1) else draft
