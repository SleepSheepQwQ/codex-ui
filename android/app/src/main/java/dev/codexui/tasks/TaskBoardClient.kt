package dev.codexui.tasks

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class NativeTaskSnapshot(val revision: Long, val tasks: List<NativeTask>, val raw: JsonObject)

data class NativeTask(
    val id: String,
    val title: String,
    val status: String,
    val progress: Double,
    val depth: Int,
    val parentId: String?,
    val requirements: String,
    val acceptance: List<String>,
    val sessionId: String?,
    val agentId: String?,
)

/** 写入失败可能已经提交，调用者必须显式重新读取，不能重放原命令。 */
class TaskBoardClientException(
    val code: String,
    val resultMayHaveCommitted: Boolean,
    message: String,
) : IOException(message)

/** 独立的人工任务板入口；不连接 app-server，不认证工人，不提供任意 RPC。 */
class TaskBoardClient(httpClient: OkHttpClient = OkHttpClient()) {
    private val directClient = httpClient.newBuilder().apply {
        // 注入的客户端只能提供连接池/调度等设施，不能夹带代理、Cookie 或鉴权拦截器。
        interceptors().clear()
        networkInterceptors().clear()
    }
        .proxy(Proxy.NO_PROXY)
        .socketFactory(SocketFactory.getDefault())
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != "127.0.0.1") throw UnknownHostException("仅允许数字回环地址")
                return listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }
        })
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .cache(null)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun read(endpoint: String): NativeTaskSnapshot = perform(endpoint, null, null, null)

    suspend fun pause(endpoint: String, id: String, expectedRevision: Long): NativeTaskSnapshot =
        perform(endpoint, "pause", id, expectedRevision)

    suspend fun resume(endpoint: String, id: String, expectedRevision: Long): NativeTaskSnapshot =
        perform(endpoint, "resume", id, expectedRevision)

    private suspend fun perform(
        endpoint: String,
        command: String?,
        id: String?,
        expectedRevision: Long?,
    ): NativeTaskSnapshot {
        val match = ENDPOINT.matchEntire(endpoint)
        val port = match?.groupValues?.get(1)?.toIntOrNull()
        if (port == null || port !in 1..65535) invalidInput("INVALID_ENDPOINT", "任务板地址必须是 http://127.0.0.1:端口，不含路径或凭据")
        val mutation = command != null
        if (mutation && (!validId(id) || expectedRevision == null || expectedRevision !in 0L until MAX_REVISION)) {
            invalidInput("INVALID_COMMAND", "任务标识或已读取版本无效，请重新读取任务板")
        }
        val request = Request.Builder()
            .url("$endpoint${if (mutation) "/api/tasks/command" else "/api/tasks"}")
            // OkHttp 会省略默认 HTTP 端口的 Host；Origin 也必须使用相同的规范形式。
            .header("Origin", if (port == 80) "http://127.0.0.1" else endpoint)
            .header("Accept", "application/json")
            .apply {
                if (mutation) {
                    val body = buildJsonObject {
                        put("command", command)
                        put("args", buildJsonArray { add(JsonPrimitive(id)) })
                        put("expectedRevision", expectedRevision!!)
                    }.toString().toRequestBody(JSON_TYPE)
                    // 即使服务器回复 503 + Retry-After: 0，也不得由 OkHttp 重放人工写命令。
                    post(object : RequestBody() {
                        override fun contentType() = body.contentType()
                        override fun contentLength() = body.contentLength()
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
                    })
                }
            }
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = directClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            val callback = object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(failure("NETWORK_FAILED", mutation))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val snapshot = response.use { reply ->
                            if (!reply.isSuccessful) {
                                val code = when {
                                    reply.code == 409 -> "REVISION_CONFLICT"
                                    reply.code in 300..399 -> "REDIRECT_REJECTED"
                                    else -> "HTTP_${reply.code}"
                                }
                                throw failure(code, mutation)
                            }
                            if (reply.headers.values("Content-Type").size != 1 ||
                                !JSON_CONTENT_TYPE.matches(reply.header("Content-Type").orEmpty())) {
                                throw failure("INVALID_RESPONSE", mutation)
                            }
                            val body = reply.body ?: throw failure("INVALID_RESPONSE", mutation)
                            if (body.contentLength() > MAX_RESPONSE_BYTES) throw failure("RESPONSE_TOO_LARGE", mutation)
                            val bytes = ByteArrayOutputStream()
                            body.byteStream().use { stream ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val read = stream.read(buffer)
                                    if (read == -1) break
                                    if (bytes.size() + read > MAX_RESPONSE_BYTES) throw failure("RESPONSE_TOO_LARGE", mutation)
                                    bytes.write(buffer, 0, read)
                                }
                            }
                            val raw = Charsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                            checkJsonDepth(raw)
                            parseSnapshot(Json.parseToJsonElement(raw))
                        }
                        if (mutation && (snapshot.revision != expectedRevision!! + 1 ||
                            snapshot.tasks.find { it.id == id }?.status != if (command == "pause") "paused" else "needs_reconcile")) {
                            throw failure("RESULT_UNKNOWN", true)
                        }
                        if (continuation.isActive) continuation.resume(snapshot)
                    } catch (error: Exception) {
                        val sanitized = if (error is TaskBoardClientException) error else failure("INVALID_RESPONSE", mutation)
                        if (continuation.isActive) continuation.resumeWithException(sanitized)
                    }
                }
            }
            try { call.enqueue(callback) } catch (_: Exception) {
                if (continuation.isActive) continuation.resumeWithException(failure("NETWORK_FAILED", mutation))
            }
        }
    }

    private fun parseSnapshot(value: JsonElement): NativeTaskSnapshot {
        val raw = value as? JsonObject ?: badResponse()
        if (raw.keys != setOf("revision", "board")) badResponse()
        val revision = integer(raw["revision"], MAX_REVISION)
        val board = raw["board"] as? JsonObject ?: badResponse()
        if (integer(board["version"], 1) != 1L) badResponse()
        val rootId = nullableId(board, "rootId")
        val rows = board["tasks"] as? JsonArray ?: badResponse()
        if (rows.size > 48) badResponse()
        val tasks = rows.map { row ->
            val task = row as? JsonObject ?: badResponse()
            val id = string(task["id"], 128).also { if (!validId(it)) badResponse() }
            val status = string(task["status"], 32).also { if (it !in STATUSES) badResponse() }
            val progress = (task["progress"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                ?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: badResponse()
            val depth = integer(task["depth"], 3).toInt()
            val parentId = nullableId(task, "parentId")
            val acceptance = (task["acceptance"] as? JsonArray)?.takeIf { it.size in 1..32 }
                ?.map { string(it, 1024) } ?: badResponse()
            if (!task.containsKey("claim")) badResponse()
            val claim = when (val claimValue = task["claim"]) {
                JsonNull -> null
                is JsonObject -> claimValue
                else -> badResponse()
            }
            if ((status in setOf("claimed", "pending_review")) != (claim != null)) badResponse()
            val agentId = claim?.let { nullableId(it, "agentId") ?: badResponse() }
            val sessionId = claim?.let { nullableId(it, "sessionId") ?: badResponse() }
            if (claim != null && integer(claim["token"], MAX_REVISION) < 1) badResponse()
            NativeTask(id, string(task["title"], 256), status, progress, depth, parentId,
                string(task["requirements"], 4096), acceptance, sessionId, agentId)
        }
        val byId = tasks.associateBy { it.id }
        if (byId.size != tasks.size || (tasks.isEmpty() != (rootId == null))) badResponse()
        if (tasks.isNotEmpty()) {
            val rootTask = byId[rootId ?: badResponse()] ?: badResponse()
            if (tasks.count { it.parentId == null } != 1 || rootTask.parentId != null) badResponse()
        }
        tasks.forEach { task ->
            if (task.parentId == null) { if (task.depth != 0) badResponse() }
            else if (byId[task.parentId]?.depth?.plus(1) != task.depth) badResponse()
        }
        return NativeTaskSnapshot(revision, tasks, raw)
    }

    private fun checkJsonDepth(raw: String) {
        var depth = 0
        var quoted = false
        var escaped = false
        raw.forEach { ch ->
            if (quoted) {
                if (escaped) escaped = false else if (ch == '\\') escaped = true else if (ch == '"') quoted = false
            } else when (ch) {
                '"' -> quoted = true
                '{', '[' -> { depth++; if (depth > 64) badResponse() }
                '}', ']' -> { depth--; if (depth < 0) badResponse() }
            }
        }
        if (depth != 0 || quoted) badResponse()
    }

    private fun integer(value: JsonElement?, maximum: Long): Long {
        val primitive = value as? JsonPrimitive ?: badResponse()
        if (primitive.isString || !INTEGER.matches(primitive.content)) badResponse()
        return primitive.content.toLongOrNull()?.takeIf { it in 0..maximum } ?: badResponse()
    }

    private fun string(value: JsonElement?, maxLength: Int): String {
        val primitive = value as? JsonPrimitive ?: badResponse()
        return primitive.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() && it.length <= maxLength && '\u0000' !in it } ?: badResponse()
    }

    private fun nullableId(objectValue: JsonObject, key: String): String? {
        if (!objectValue.containsKey(key)) badResponse()
        if (objectValue[key] == JsonNull) return null
        return string(objectValue[key], 128).also { if (!validId(it)) badResponse() }
    }

    private fun validId(value: String?): Boolean = value != null && value.isNotBlank() &&
        value == value.trim() && value.length <= 128 && value.none { it.code in 0..31 || it.code in 127..159 } &&
        value.split(ID_SEPARATOR).none { it in setOf("__proto__", "prototype", "constructor") }

    private fun badResponse(): Nothing = throw IllegalArgumentException("任务快照格式无效")
    private fun invalidInput(code: String, message: String): Nothing = throw TaskBoardClientException(code, false, message)
    private fun failure(code: String, mutation: Boolean) = TaskBoardClientException(code, mutation,
        if (mutation) "任务操作结果未确认（$code），可能已经提交；请显式重新读取核对，不要重试原命令"
        else "无法读取任务板（$code），请检查本地任务服务后重新读取")

    private companion object {
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_REVISION = 9_007_199_254_740_991L
        val ENDPOINT = Regex("http://127\\.0\\.0\\.1:([1-9][0-9]{0,4})")
        val INTEGER = Regex("0|[1-9][0-9]*")
        val ID_SEPARATOR = Regex("[./\\[\\]\\\\'\"]+")
        val JSON_CONTENT_TYPE = Regex("application/json(?:\\s*;\\s*charset=utf-8)?", RegexOption.IGNORE_CASE)
        val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        val STATUSES = setOf("ready", "claimed", "pending_review", "archived", "paused", "needs_reconcile", "rework_exhausted")
    }
}
