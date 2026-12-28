package dev.codexui.transport

import dev.codexui.domain.ServerRequest
import dev.codexui.domain.answerResult
import dev.codexui.domain.decision
import dev.codexui.domain.invalidRequestCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.Closeable
import java.net.ConnectException
import java.net.Proxy
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

enum class SocketState {
    DISCONNECTED,
    CONNECTING,
    OPEN,
    INITIALIZING,
    READY,
    ERROR,
}

/**
 * Native app-server WebSocket transport.
 *
 * There is deliberately no wrapper envelope here. Every text frame is one
 * app-server protocol message. The client also owns the initialize barrier:
 * only one initialize request is allowed per connection, and the
 * `initialized` notification is sent after its response succeeds.
 */
class CodexWebSocketClient(
    httpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build(),
    private val json: Json = Json,
) : Closeable {
    private val directClient = httpClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .build()

    private val sequence = AtomicLong(1)
    private val pending = mutableMapOf<String, CompletableDeferred<CodexMessage.Result>>()
    private var inbox = ServerRequestInbox()
    private val _state = MutableStateFlow(SocketState.DISCONNECTED)
    private val incoming = Channel<Pair<Long, CodexMessage>>(Channel.BUFFERED)
    private val generation = AtomicLong()

    private var socket: WebSocket? = null
    private var closed = false

    val state: StateFlow<SocketState> = _state.asStateFlow()
    val messages: Flow<CodexMessage> = incoming.receiveAsFlow().mapNotNull { (source, message) ->
        message.takeIf {
            source == generation.get() &&
                (message is CodexMessage.Closed || state.value !in terminalStates)
        }
    }

    @Synchronized
    fun connect(endpoint: String, bearerToken: String? = null): String {
        check(!closed) { "WebSocket client is closed" }
        val (url, request) = AppServerEndpoint.request(endpoint, bearerToken)
        val source = generation.incrementAndGet()
        socket?.cancel()
        socket = null
        _state.value = SocketState.CONNECTING
        failPending("连接已替换")

        socket = directClient.newWebSocket(request, object : WebSocketListener() {
            private fun emit(message: CodexMessage) {
                if (generation.get() == source) {
                    incoming.trySendBlocking(source to message)
                }
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@CodexWebSocketClient) {
                    if (socket !== webSocket) return
                    _state.value = SocketState.OPEN
                }
                emit(CodexMessage.Opened(url))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation.get() != source) return
                when (val message = json.decodeFrame(text)) {
                    is CodexMessage.ProtocolError -> fail(webSocket, message.reason)
                    is CodexMessage.Result -> {
                        val reply = synchronized(this@CodexWebSocketClient) {
                            if (socket !== webSocket) return
                            pending.remove(message.id.requestKey())
                        }
                        // Late, duplicate and wrong-type responses must not reach the event queue.
                        reply?.complete(message)
                    }
                    is CodexMessage.Request -> {
                        val request = try {
                            synchronized(this@CodexWebSocketClient) {
                                if (socket !== webSocket || state.value != SocketState.READY) return
                                inbox.receive(message.value) ?: return
                            }
                        } catch (error: ServerRequestInbox.ConflictingId) {
                            return fail(webSocket, error.message.orEmpty())
                        }
                        val code = request.invalidRequestCode()
                        if (code == null) {
                            emit(CodexMessage.Request(request))
                        } else if (!reply(request, error = buildJsonObject {
                            put("code", code)
                            put("message", if (code == -32601) "Unsupported server request" else "Invalid request parameters")
                        })) {
                            fail(webSocket, "无法拒绝不支持的请求，请重新连接")
                        }
                    }
                    is CodexMessage.Notification -> {
                        val updates = synchronized(this@CodexWebSocketClient) {
                            if (socket !== webSocket || state.value != SocketState.READY) return
                            inbox.observe(message)
                        }
                        updates.forEach { emit(it) }
                        emit(message)
                    }
                    else -> Unit
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                fail(webSocket, "app-server 需要文本帧，请检查协议版本")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (terminate(webSocket, SocketState.DISCONNECTED, "后端已关闭连接 ($code)")) {
                    emit(CodexMessage.Closed(
                        "后端已关闭连接 ($code)，请检查 app-server 后重连",
                        retryable = code in setOf(1000, 1001, 1011, 1012, 1013, 1014),
                    ))
                }
            }

            private fun fail(ws: WebSocket, reason: String, retryable: Boolean = false) {
                if (!terminate(ws, SocketState.ERROR, reason)) return
                ws.cancel()
                emit(CodexMessage.Closed(reason, retryable))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val reason = when {
                    code == 401 || code == 403 ->
                        "鉴权失败 (HTTP $code)，请核对 capability token 后重新连接"
                    code == 400 || code == 404 ->
                        "握手失败 (HTTP $code)，请检查端口是否被旧桥占用"
                    code != null -> "WebSocket 握手失败 (HTTP $code)，请检查端口和协议"
                    t is ConnectException -> "无法连接，请在 Termux 启动 codex app-server --listen $url"
                    t is SocketTimeoutException -> "连接超时，请检查 app-server 是否运行"
                    else -> "WebSocket 连接失败，请检查后端、端口和协议"
                }
                val transient = if (code != null) code in setOf(408, 502, 503, 504)
                    else t is java.io.IOException && t !is ProtocolException && t !is SSLException
                fail(webSocket, reason, retryable = transient)
            }
        })
        return url
    }

    /**
     * Sends one app-server request and waits for the matching response.
     * Numeric and string IDs are kept distinct all the way through resolution.
     */
    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = 60_000,
    ): JsonElement? {
        val handshake = method == "initialize"
        val id = JsonPrimitive(sequence.getAndIncrement())
        val key = id.requestKey()
        val reply = CompletableDeferred<CodexMessage.Result>()
        val frame = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }

        val ws = synchronized(this) {
            val active = checkNotNull(socket) { "WebSocket 未连接" }
            if (handshake) {
                check(state.value == SocketState.OPEN) { "每条连接只能初始化一次" }
                _state.value = SocketState.INITIALIZING
            } else {
                check(state.value == SocketState.READY) { "app-server 尚未初始化" }
            }
            pending[key] = reply
            active
        }

        return try {
            check(ws.send(frame.toString())) { "发送 $method 失败" }
            val message = withTimeout(timeoutMs.coerceAtLeast(1)) { reply.await() }
            message.error?.let { throw RpcException(it) }
            synchronized(this) {
                check(socket === ws) { "连接已变更" }
                if (handshake) {
                    check(message.result.isInitializeResponse()) { "初始化响应不兼容，请核对 CLI 版本" }
                    check(ws.send("""{"method":"initialized"}""")) { "初始化确认发送失败" }
                    _state.value = SocketState.READY
                }
            }
            message.result
        } catch (error: Throwable) {
            if (handshake && terminate(ws, SocketState.ERROR, "初始化失败")) ws.cancel()
            throw error
        } finally {
            synchronized(this) { pending.remove(key) }
        }
    }

    fun decide(request: ServerRequest, allow: Boolean): Boolean {
        val result = request.decision(allow) ?: return false
        return reply(request, result)
    }

    fun answer(request: ServerRequest, answers: Map<String, String>): Boolean {
        val result = request.answerResult(answers) ?: return false
        return reply(request, result)
    }

    /** Socket replacement, remote resolution and reply admission share one lock. */
    @Synchronized
    private fun reply(request: ServerRequest, result: JsonObject? = null, error: JsonObject? = null): Boolean {
        val ws = socket ?: return false
        if (state.value != SocketState.READY || !inbox.isCurrent(request)) return false
        val frame = buildJsonObject {
            put("id", request.id)
            if (error != null) put("error", error)
            else put("result", checkNotNull(result))
        }
        if (!ws.send(frame.toString())) return false
        inbox.retire(request.id)
        return true
    }

    @Synchronized
    fun disconnect() {
        generation.incrementAndGet()
        val ws = socket
        socket = null
        _state.value = SocketState.DISCONNECTED
        failPending("连接已断开")
        ws?.cancel()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        disconnect()
        incoming.close()
    }

    @Synchronized
    private fun terminate(ws: WebSocket, status: SocketState, reason: String): Boolean {
        if (socket !== ws) return false
        socket = null
        _state.value = status
        failPending(reason)
        return true
    }

    private fun failPending(reason: String) {
        inbox = ServerRequestInbox()
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(SocketClosedException(reason)) }
    }

    private companion object {
        val terminalStates = setOf(SocketState.DISCONNECTED, SocketState.ERROR)
    }
}

/** The corresponding Closed event owns retry policy, including during initialize. */
internal class SocketClosedException(reason: String) : IllegalStateException(reason)
