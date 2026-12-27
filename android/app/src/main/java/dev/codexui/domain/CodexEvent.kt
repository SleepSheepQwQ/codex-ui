package dev.codexui.domain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

data class CodexEvent(
    val method: String,
    val params: JsonObject,
    val receivedAt: Long = System.currentTimeMillis(),
)

data class ServerRequest(
    val id: JsonPrimitive,
    val method: String,
    val params: JsonObject,
    val receivedAt: Long = System.currentTimeMillis(),
)

data class ModelOption(
    val id: String,
    val displayName: String = id,
    val isDefault: Boolean = false,
    val supportedEfforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
)

data class ThreadSummary(
    val id: String,
    val name: String? = null,
    val preview: String? = null,
    val cwd: String? = null,
    val updatedAt: Long? = null,
)

data class StreamItem(
    val id: String,
    val type: String,
    val text: String = "",
    val turnId: String? = null,
    val completed: Boolean = false,
    val status: String? = null,
    val output: String = "",
)

data class TokenUsage(
    val modelContextWindow: Long? = null,
    val totalTokens: Long? = null,
    val inputTokens: Long? = null,
    val cachedInputTokens: Long? = null,
    val outputTokens: Long? = null,
    val lastInputTokens: Long? = null,
    val lastCachedInputTokens: Long? = null,
) {
    val freeTokens: Long?
        get() {
            val window = modelContextWindow?.takeIf { it > 0 } ?: return null
            return lastInputTokens?.let { maxOf(0L, window - it) }
        }

    val usedPercent: Double?
        get() {
            val window = modelContextWindow ?: return null
            if (window <= 0L) return null
            return lastInputTokens?.let { it.toDouble() / window * 100.0 }
        }

    companion object {
        fun from(payload: JsonObject): TokenUsage {
            val total = payload["total"] as? JsonObject
            val last = payload["last"] as? JsonObject
            return TokenUsage(
                modelContextWindow = payload.long("modelContextWindow"),
                totalTokens = total?.long("totalTokens"),
                inputTokens = total?.long("inputTokens"),
                cachedInputTokens = total?.long("cachedInputTokens"),
                outputTokens = total?.long("outputTokens"),
                lastInputTokens = last?.long("inputTokens"),
                lastCachedInputTokens = last?.long("cachedInputTokens"),
            )
        }
    }
}

data class ConversationState(
    val endpoint: String = "http://127.0.0.1:8787",
    val connection: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectionMessage: String? = null,
    val bridgePid: Long? = null,
    val cwd: String? = null,
    val threadId: String? = null,
    val turnId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val busy: Boolean = false,
    val submitting: Boolean = false,
    val turnCount: Int = 0,
    val usage: TokenUsage? = null,
    val models: List<ModelOption> = emptyList(),
    val threads: List<ThreadSummary> = emptyList(),
    val events: List<CodexEvent> = emptyList(),
    val items: Map<String, StreamItem> = emptyMap(),
    val requests: List<ServerRequest> = emptyList(),
    val lastError: JsonObject? = null,
    val lastAgentText: String? = null,
) {
    val ready: Boolean get() = connection == ConnectionStatus.CONNECTED && !submitting
}

sealed interface CodexAction {
    data class SocketStateChanged(
        val status: ConnectionStatus,
        val message: String? = null,
    ) : CodexAction

    data class BridgeStarted(
        val pid: Long?,
        val cwd: String?,
    ) : CodexAction

    data class BridgeExited(
        val message: String,
    ) : CodexAction

    data class Notification(
        val event: CodexEvent,
    ) : CodexAction

    data class RequestReceived(
        val request: ServerRequest,
    ) : CodexAction

    data class RequestResolved(
        val id: JsonPrimitive,
    ) : CodexAction

    data class ModelsLoaded(
        val models: List<ModelOption>,
    ) : CodexAction

    data class ThreadsLoaded(
        val threads: List<ThreadSummary>,
    ) : CodexAction

    data class ThreadSelected(
        val threadId: String,
        val cwd: String? = null,
        val turns: List<JsonObject> = emptyList(),
        val model: String? = null,
        val effort: String? = null,
        val active: Boolean = false,
    ) : CodexAction

    data class TurnSelected(
        val turnId: String,
    ) : CodexAction

    data class Error(
        val message: String,
    ) : CodexAction
}

private fun JsonObject.long(name: String): Long? =
    (this[name] as? JsonPrimitive)?.longOrNull

fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull
