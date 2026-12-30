package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import kotlin.math.roundToInt

internal data class ChatHeader(
    val title: String,
    val connection: ConnectionStatus,
    val details: String,
    val execution: String,
)

internal fun ConversationState.chatHeader(): ChatHeader {
    val connected = connection == ConnectionStatus.CONNECTED
    val available = connected && !creatingThread && !resumeFailed
    val active = available && threadId != null
    val title = when {
        !available || threadId == null -> "新对话"
        !threadTitle.isNullOrBlank() -> threadTitle
        newThreads.any { it.id == threadId } -> "新对话 · ${threadId.takeLast(8)}"
        else -> "会话 · ${threadId.takeLast(8)}"
    }
    val selected = if (available && !loadingModels && !pendingChoice) {
        models.firstOrNull { it.id == model && it.id.isNotBlank() }
    } else null
    val strength = effort?.takeIf { selected != null && it in selected.supportedEfforts }
    val percent = usage?.usedPercent?.takeIf { active && it >= 0 }?.let { "${it.roundToInt()}%" }
    val execution = when {
        !connected -> "—"
        creatingThread -> "新建中"
        resumeFailed -> "恢复失败"
        deliveryUncertain -> "待核对"
        busy -> "进行中"
        awaitingTurn || submitting -> "处理中"
        !active -> "空闲"
        lastTurnStatus == "interrupted" -> "已中断"
        lastTurnStatus == "failed" -> "失败"
        lastTurnStatus == "completed" -> "已完成"
        else -> "空闲"
    }
    return ChatHeader(title, connection,
        "${selected?.id ?: "—"} · ${strength ?: "—"} · 上下文 ${percent ?: "—"}", execution)
}
