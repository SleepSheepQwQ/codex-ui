package dev.codexui.host

import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class McpHttpReply(val status: Int, val body: String = "")

/** 无状态 Streamable HTTP 的 JSON 响应子集；不冒充旧 SSE、OAuth 或远程公网服务。 */
class McpHostAdapter(private val runtime: HostRuntime) {
    companion object {
        val versions = setOf("2025-03-26", "2025-06-18", "2025-11-25")
        const val MAX_BYTES = 65_536
    }
    private val permits = mutableMapOf<String, HostPermit>()
    private val random by lazy { SecureRandom() }
    @Synchronized
    fun expose(permit: HostPermit): String {
        runtime.describe(permit)
        permits.entries.removeAll { !runtime.isActive(it.value) }
        check(permits.size < 48) { "MCP 能力凭证过多，请先撤销旧凭证" }
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        permits[token] = permit
        return token
    }
    @Synchronized
    fun revoke(token: String) { permits.remove(token)?.let(runtime::revoke) }
    @Synchronized
    fun close() { permits.values.forEach(runtime::revoke); permits.clear() }
    @Synchronized
    private fun resolve(bearer: String?): HostPermit? {
        val token = bearer?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ") ?: return null
        return permits[token]?.takeIf(runtime::isActive)
    }
    /** HTTP 层在读取 body 前拒绝未授权客户端；handle 仍会再次检查，避免撤权竞态。 */
    fun accepts(bearer: String?): Boolean = resolve(bearer) != null

    suspend fun handle(body: String, bearer: String?, protocolVersion: String? = null): McpHttpReply {
        val permit = resolve(bearer) ?: return McpHttpReply(401)
        if (protocolVersion != null && protocolVersion !in versions) return McpHttpReply(400)
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return McpHttpReply(413)
        // 在 JSON 解析前限深，避免畸形文档递归耗尽解析器栈。
        var depth = 0; var quoted = false; var escaped = false
        for (char in body) {
            if (quoted) { if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false }
            else when (char) { '"' -> quoted = true; '{', '[' -> { depth++; if (depth > 24) return McpHttpReply(400) }; '}', ']' -> depth-- }
        }
        val parsed = try { Json.parseToJsonElement(body) } catch (_: Exception) { return rpcError(JsonNull, -32700, "Invalid JSON request") }
        val frame = parsed as? JsonObject ?: return rpcError(JsonNull, -32600, "Invalid request")
        val id = frame["id"] ?: JsonNull
        if (frame["jsonrpc"] != JsonPrimitive("2.0") || frame.keys.any { it !in setOf("jsonrpc", "id", "method", "params") } ||
            (id !is JsonNull && (id !is JsonPrimitive || id.content.length > 256 || !id.isString && id.longOrNull == null))) return rpcError(JsonNull, -32600, "Invalid request")
        val method = (frame["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return rpcError(id, -32600, "Missing method")
        val params = frame["params"]?.let { it as? JsonObject ?: return rpcError(id, -32602, "Invalid params") } ?: buildJsonObject {}
        // JSON-RPC notifications 不返回 RPC 响应，包含未知通知；不运行有副作用的 request 方法。
        if ("id" !in frame) return McpHttpReply(202)
        if (id == JsonNull) return rpcError(id, -32600, "Request id cannot be null")
        val result: JsonElement = when (method) {
            "initialize" -> {
                val requested = (params["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return rpcError(id, -32602, "Missing protocolVersion")
                if (params["capabilities"] !is JsonObject || params["clientInfo"] !is JsonObject) return rpcError(id, -32602, "Invalid initialization")
                buildJsonObject {
                    put("protocolVersion", if (requested in versions) requested else "2025-11-25")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject { put("listChanged", false) }) })
                    put("serverInfo", buildJsonObject { put("name", "codex-ui-host"); put("version", "1") })
                }
            }
            "ping" -> buildJsonObject {}
            "tools/list" -> {
                if (params.keys.any { it != "_meta" }) return rpcError(id, -32602, "Pagination is not available")
                val tools = try { runtime.describe(permit) } catch (_: HostRuntimeException) { return McpHttpReply(401) }
                buildJsonObject { put("tools", JsonArray(tools.map { (service, action) -> buildJsonObject {
                    put("name", "$service.${action.name}"); put("description", action.description); put("inputSchema", action.inputSchema)
                } })) }
            }
            "tools/call" -> {
                if (params.keys.any { it !in setOf("name", "arguments", "_meta") }) return rpcError(id, -32602, "Invalid tool call")
                val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val tools = try { runtime.describe(permit) } catch (_: HostRuntimeException) { return McpHttpReply(401) }
                val (service, action) = tools.firstOrNull { (service, action) -> "$service.${action.name}" == name }
                    ?: return rpcError(id, -32602, "Unknown or unauthorized tool")
                val args = params["arguments"]?.let { it as? JsonObject ?: return rpcError(id, -32602, "Arguments must be an object") } ?: buildJsonObject {}
                try {
                    val value = runtime.call(permit, service, action.name, args)
                    if (fits(value, MAX_BYTES / 4)) toolResult(value, false)
                    else toolResult(buildJsonObject { put("code", "RESULT_TOO_LARGE"); put("message", "结果超过传输上限；写入可能已提交，请缩小读取范围且不要重放写入") }, true)
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    val code = (error as? HostRuntimeException)?.code ?: "CAPABILITY_FAILED"
                    // 不把文件路径、输入或任意底层异常原样暴露给模型。
                    toolResult(buildJsonObject { put("code", code); put("message", "调用失败；先核对状态，不要自动重放写入") }, true)
                }
            }
            else -> return rpcError(id, -32601, "Method not found")
        }
        val reply = buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }
        if (!fits(reply, MAX_BYTES)) return rpcError(id, -32603, "Response exceeds transport limit; narrow capability scope")
        return McpHttpReply(200, reply.toString())
    }

    /** 保守计算编码上界，不先序列化超大/超深的服务输出。 */
    private fun fits(value: JsonElement, limit: Int): Boolean {
        var remaining = limit.toLong()
        fun quoted(text: String) {
            remaining -= 2
            for (char in text) {
                remaining -= when {
                    char == '"' || char == '\\' || char in "\b\u000c\n\r\t" -> 2
                    char < ' ' -> 6
                    char.code < 128 -> 1
                    char.code < 2048 -> 2
                    else -> 3 // 代理对按 6 字节估计，保守大于 UTF-8 实际 4 字节。
                }
                if (remaining < 0) return
            }
        }
        fun visit(node: JsonElement, depth: Int): Boolean {
            if (depth > 24 || remaining < 0) return false
            remaining -= 2
            when (node) {
                is JsonObject -> for ((key, child) in node) {
                    quoted(key); remaining -= 2
                    if (!visit(child, depth + 1)) return false
                }
                is JsonArray -> for (child in node) { remaining--; if (!visit(child, depth + 1)) return false }
                is JsonPrimitive -> if (node.isString) quoted(node.content) else { remaining -= node.content.length }
            }
            return remaining >= 0
        }
        return visit(value, 0)
    }

    private fun toolResult(value: JsonElement, failed: Boolean) = buildJsonObject {
        put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", value.toString()) })))
        if (value is JsonObject) put("structuredContent", value)
        put("isError", failed)
    }
    private fun rpcError(id: JsonElement, code: Int, message: String) = McpHttpReply(200, buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id); put("error", buildJsonObject { put("code", code); put("message", message) })
    }.toString())
}
