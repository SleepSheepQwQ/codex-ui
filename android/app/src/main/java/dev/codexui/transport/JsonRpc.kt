package dev.codexui.transport

import dev.codexui.domain.ServerRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Frames spoken directly by `codex app-server` over WebSocket.
 *
 * The app-server intentionally omits the JSON-RPC 2.0 envelope marker on the
 * wire. A frame with `id` and `method` is a server request, a frame with only
 * `method` is a notification, and a frame with `id` plus `result` or `error`
 * is a response.
 */
sealed interface CodexMessage {
    data class Result(
        val id: JsonPrimitive,
        val result: JsonElement?,
        val error: JsonObject? = null,
    ) : CodexMessage

    data class Notification(
        val method: String,
        val params: JsonObject,
    ) : CodexMessage

    data class Request(val value: ServerRequest) : CodexMessage

    // Local queue update, not a synthetic app-server notification.
    data class RequestExpired(val id: JsonPrimitive) : CodexMessage

    data class Opened(val endpoint: String) : CodexMessage

    data class Closed(val reason: String, val retryable: Boolean = false) : CodexMessage

    data class ProtocolError(val reason: String) : CodexMessage
}

class RpcException(val error: JsonObject) : IllegalStateException(
    (error["message"] as? JsonPrimitive)?.contentOrNull ?: "app-server 拒绝请求",
)

private val JsonElement?.stringValue: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private val JsonElement?.integer: Boolean
    get() = this is JsonPrimitive && !isString && longOrNull != null

internal fun JsonElement?.isInitializeResponse(): Boolean =
    this is JsonObject && listOf("userAgent", "codexHome", "platformFamily", "platformOs")
        .all { this[it].stringValue != null }

internal fun Json.decodeFrame(text: String): CodexMessage {
    fun invalid() = CodexMessage.ProtocolError("app-server 消息格式不兼容，请核对 CLI 版本和端口")
    val obj = try {
        parseToJsonElement(text) as? JsonObject ?: return invalid()
    } catch (_: IllegalArgumentException) {
        return invalid()
    }
    if (obj["type"].stringValue == "bridge") {
        return CodexMessage.ProtocolError("此端口运行的是旧桥，请改用 codex app-server 的监听端口")
    }
    val id = obj["id"] as? JsonPrimitive
    if ("id" in obj && (id == null || (!id.isString && !id.integer))) return invalid()
    val result = "result" in obj
    val error = "error" in obj
    if ("method" in obj) {
        val method = obj["method"].stringValue?.takeIf { it.isNotBlank() } ?: return invalid()
        if (result || error) return invalid()
        val params = when (val raw = obj["params"]) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> raw
            else -> return invalid()
        }
        return if (id == null) CodexMessage.Notification(method, params)
        else CodexMessage.Request(ServerRequest(id, method, params))
    }
    if (id == null || result == error) return invalid()
    val failure = if (error) {
        val detail = obj["error"] as? JsonObject ?: return invalid()
        if (!detail["code"].integer || detail["message"].stringValue == null) return invalid()
        detail
    } else null
    return CodexMessage.Result(id, obj["result"], failure)
}

/**
 * JSON-RPC permits numeric and string IDs. Prefixing the type prevents
 * numeric `1` from colliding with string `"1"` in the pending request table.
 */
fun JsonPrimitive.requestKey(): String =
    when {
        isString -> "s:${contentOrNull.orEmpty()}"
        longOrNull != null -> "n:$longOrNull"
        else -> "x:${toString()}"
    }
