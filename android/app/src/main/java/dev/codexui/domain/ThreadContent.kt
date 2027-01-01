package dev.codexui.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

fun JsonObject.threadCwd(): String? =
    objects("environments").firstOrNull()?.string("cwd") ?: string("cwd")

internal fun JsonObject.threadSummary() = ThreadSummary(
    id = text("id") ?: error("会话缺少 ID"),
    name = text("name"),
    preview = text("preview"),
    cwd = threadCwd()?.takeIf { it.isNotBlank() },
    updatedAt = (this["updatedAt"] as? JsonPrimitive)?.longOrNull
        ?: (this["recencyAt"] as? JsonPrimitive)?.longOrNull,
)

fun JsonObject.threadSelection(expectedId: String? = null): CodexAction.ThreadSelected {
    val thread = this["thread"] as? JsonObject ?: error("未返回会话数据")
    val id = thread.text("id") ?: error("未返回会话 ID")
    check(expectedId == null || id == expectedId) { "返回的会话 ID 不匹配" }
    return CodexAction.ThreadSelected(
        threadId = id,
        cwd = thread.threadCwd() ?: string("cwd"),
        turns = thread.objects("turns"),
        model = string("model") ?: thread.string("model"),
        effort = string("reasoningEffort") ?: thread.string("reasoningEffort"),
        active = (thread["status"] as? JsonObject)?.string("type") == "active",
    )
}

private fun JsonObject.content(key: String) =
    (this[key] as? JsonArray)?.mapNotNull {
        when (it) {
            is JsonPrimitive -> it.contentOrNull
            is JsonObject -> it.string("text") ?: it.string("type")?.let { type -> "[$type]" }
            else -> null
        }
    }?.joinToString("\n")?.takeIf { it.isNotEmpty() } ?: string(key)

/** History snapshots and live item notifications share one decoding path. */
fun JsonObject.streamItem(turnId: String?, completed: Boolean, previous: StreamItem? = null): StreamItem? {
    val id = string("id") ?: return null
    val type = string("type") ?: previous?.type ?: "unknown"
    val collaboration = collaborationDetails(type, previous?.collaboration)
    val body = when (type) {
        "collabAgentToolCall", "subAgentActivity" -> collaboration?.summary
        "userMessage" -> content("content")
        "reasoning" -> content("content") ?: content("summary")
        "agentMessage", "plan" -> string("text")
        "commandExecution" -> string("command") ?: content("commandLine")
        "fileChange" -> objects("changes").mapNotNull { it.string("path") }.joinToString("\n")
        "mcpToolCall", "dynamicToolCall" -> listOfNotNull(
            string("server"), string("tool"), this["arguments"]?.toString(),
        ).joinToString(" ")
        "webSearch" -> string("query")
        else -> string("text") ?: toString().take(2_000)
    }
    return StreamItem(
        id = id,
        type = type,
        text = body?.takeIf { it.isNotEmpty() } ?: previous?.text.orEmpty(),
        turnId = turnId ?: previous?.turnId,
        completed = completed,
        status = string("status") ?: previous?.status,
        output = ((string("aggregatedOutput") ?: string("output"))?.takeIf { it.isNotEmpty() }
            ?: previous?.output.orEmpty())
            .takeLast(MAX_TOOL_OUTPUT),
        collaboration = collaboration,
    )
}

const val MAX_TOOL_OUTPUT = 20_000
