package dev.codexui.domain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.Serializable

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    INITIALIZING,
    RECONNECTING,
    RESTORING,
    CONNECTED,
    ERROR,
}

data class CodexEvent(
    val method: String,
    val params: JsonObject,
    val receivedAt: Long = System.currentTimeMillis(),
) {
    val threadId: String? get() = params.string("threadId") ?: (params["thread"] as? JsonObject)?.string("id")
}

data class ServerRequest(
    val id: JsonPrimitive,
    val method: String,
    val params: JsonObject,
    val receivedAt: Long = System.currentTimeMillis(),
    val changes: List<FileEdit> = emptyList(),
)

data class ModelOption(
    val id: String,
    val displayName: String = id,
    val isDefault: Boolean = false,
    val supportedEfforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
)

@Serializable
data class ThreadChoice(val model: String, val effort: String? = null) {
    fun availableIn(models: List<ModelOption>): ThreadChoice? {
        val option = models.firstOrNull { it.id == model } ?: return null
        return copy(effort = effort?.takeIf { it in option.supportedEfforts })
    }
}

enum class ThreadOperation(val label: String, val method: String) {
    ARCHIVE("归档", "thread/archive"),
    DELETE("删除", "thread/delete"),
}

data class ThreadSummary(
    val id: String,
    val name: String? = null,
    val preview: String? = null,
    val cwd: String? = null,
    val updatedAt: Long? = null,
) {
    /** A sparse page can complete a local row without erasing its other fields. */
    fun withFallback(previous: ThreadSummary?) = if (previous == null) this else copy(
        name = name ?: previous.name,
        preview = preview ?: previous.preview,
        cwd = cwd ?: previous.cwd,
        updatedAt = updatedAt ?: previous.updatedAt,
    )
}

data class StreamItem internal constructor(
    val id: String,
    val type: String,
    internal val body: StreamText,
    val turnId: String? = null,
    val completed: Boolean = false,
    val status: String? = null,
    internal val log: StreamText,
    val outputTruncated: Boolean = false,
) {
    constructor(
        id: String, type: String, text: String = "", turnId: String? = null,
        completed: Boolean = false, status: String? = null, output: String = "",
        outputTruncated: Boolean = false,
    ) : this(id, type, StreamText.of(text), turnId, completed, status, StreamText.of(output), outputTruncated)

    val text: String get() = body.toString()
    val output: String get() = log.toString()
    val key: String get() = keyFor(turnId, id)

    companion object {
        // Item IDs can recur in other turns. A String also works as a saveable LazyColumn key.
        fun keyFor(turnId: String?, id: String): String = "${turnId?.length ?: -1}:${turnId.orEmpty()}$id"
    }
}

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
    val endpoint: String = "ws://127.0.0.1:8787",
    val connection: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectionMessage: String? = null,
    val cwd: String? = null,
    val threadId: String? = null,
    val turnId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val busy: Boolean = false,
    val submitting: Boolean = false,
    val deliveryUncertain: Boolean = false,
    val resumeFailed: Boolean = false,
    val awaitingTurn: Boolean = false,
    val turnCount: Int = 0,
    // Keep turn outcomes separate from individual tool results. A terminal
    // notification without a status still closes the turn for deduplication.
    val finishedTurns: Map<String, String?> = emptyMap(),
    val lastFinishedTurnId: String? = null,
    val lastTurnStatus: String? = null,
    val historyCursor: String? = null,
    val loadingHistory: Boolean = false,
    val threadsCursor: String? = null,
    val loadingThreads: Boolean = false,
    val creatingThread: Boolean = false,
    val usage: TokenUsage? = null,
    val models: List<ModelOption> = emptyList(),
    val loadingModels: Boolean = false,
    val newThreads: List<ThreadSummary> = emptyList(),
    val threads: List<ThreadSummary> = emptyList(),
    val retainedThreadIds: Set<String> = emptySet(),
    val threadChoices: Map<String, ThreadChoice> = emptyMap(),
    val checkedThreads: Set<String> = emptySet(),
    val threadFailures: Map<String, String> = emptyMap(),
    val batchRunning: Boolean = false,
    val events: List<CodexEvent> = emptyList(),
    val items: Map<String, StreamItem> = emptyMap(),
    val requests: List<ServerRequest> = emptyList(),
    val lastError: JsonObject? = null,
    internal val lastReply: StreamText? = null,
    // The selected thread need not be in the currently loaded history page.
    val threadTitle: String? = null,
) {
    val lastAgentText: String? get() = lastReply?.toString()
    val finishedTurnIds: Set<String> get() = finishedTurns.keys
    val allThreads: List<ThreadSummary> get() = newThreads + threads
    internal fun findThread(id: String?): ThreadSummary? = if (id == null) null else
        newThreads.firstOrNull { it.id == id } ?: threads.firstOrNull { it.id == id }

    val ready: Boolean get() = connection == ConnectionStatus.CONNECTED && !submitting && !creatingThread && !batchRunning
    // thread/resume precedes model/list during reconnect. Do not silently
    // start the first turn with the server's model instead of the saved one.
    val pendingChoice: Boolean get() = threadId != null && threadId in threadChoices && models.isEmpty()
    val canSend: Boolean get() = ready && !deliveryUncertain && !resumeFailed &&
        (if (busy) turnId != null else !pendingChoice)
    val knownTurnCount: Int? get() = turnCount.takeIf { threadId != null && historyCursor == null && !loadingHistory }
}

sealed interface CodexAction {
    data class SocketStateChanged(
        val status: ConnectionStatus,
        val message: String? = null,
    ) : CodexAction

    data class ConnectionLost(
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
        val nextCursor: String? = null,
        val append: Boolean = false,
    ) : CodexAction

    data class ThreadRemoved(val id: String, val operation: ThreadOperation) : CodexAction

    data class ThreadSelected(
        val threadId: String,
        val cwd: String? = null,
        val turns: List<JsonObject> = emptyList(),
        val model: String? = null,
        val effort: String? = null,
        val active: Boolean = false,
        val historyCursor: String? = null,
        // Set only for a confirmed thread/start response, never for resume or a notification.
        val createdThread: ThreadSummary? = null,
        val threadTitle: String? = null,
    ) : CodexAction

    data class OlderTurns(
        val threadId: String,
        val cursor: String,
        val turns: List<JsonObject>,
        val nextCursor: String?,
    ) : CodexAction

    data class TurnSelected(
        val turnId: String,
        val threadId: String,
    ) : CodexAction

    data class Error(
        val message: String,
    ) : CodexAction
}

private fun JsonObject.long(name: String): Long? =
    (this[name] as? JsonPrimitive)?.longOrNull

fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull
