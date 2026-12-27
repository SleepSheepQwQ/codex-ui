package dev.codexui.transport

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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class SocketState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

/**
 * Native counterpart of public/app.js's bridge client.
 *
 * It only knows the small server.mjs envelope (`call`, `result`, `note`,
 * `request`, `respond`). app-server methods and their params remain JSON data.
 */
class CodexWebSocketClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build(),
    private val json: Json = Json,
) : Closeable {
    private val sequence = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement?>>()
    private val _state = MutableStateFlow(SocketState.DISCONNECTED)
    // A single reducer consumes frames. Back-pressure the OkHttp reader rather
    // than dropping approvals or text deltas during a burst.
    private val incoming = Channel<Pair<Long, BridgeMessage>>(Channel.BUFFERED)
    private val generation = AtomicLong()

    @Volatile
    private var socket: WebSocket? = null

    val state: StateFlow<SocketState> = _state.asStateFlow()
    val messages: Flow<BridgeMessage> = incoming.receiveAsFlow().mapNotNull { (source, message) ->
        message.takeIf { source == generation.get() }
    }

    @Synchronized
    fun connect(endpoint: String) {
        val source = generation.incrementAndGet()
        socket?.cancel()
        socket = null
        failPending(IllegalStateException("socket replaced"))
        val url = toWebSocketUrl(endpoint)
        _state.value = SocketState.CONNECTING

        val request = Request.Builder().url(url).build()
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            private fun emit(message: BridgeMessage) {
                if (generation.get() == source) incoming.trySendBlocking(source to message)
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@CodexWebSocketClient) {
                    if (socket === webSocket) _state.value = SocketState.CONNECTED
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation.get() == source) parseMessage(text, ::emit)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onMessage(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val message = "socket closed: $code $reason"
                disconnect(webSocket, SocketState.DISCONNECTED, IllegalStateException(message))
                emit(BridgeMessage.Closed(message))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                disconnect(webSocket, SocketState.ERROR, t)
                emit(BridgeMessage.Closed(t.message ?: "WebSocket failure"))
            }
        })
    }

    @Synchronized
    private fun disconnect(ws: WebSocket, status: SocketState, error: Throwable) {
        if (socket !== ws) return
        socket = null
        _state.value = status
        failPending(error)
    }

    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = 60_000,
    ): JsonElement? {
        val ws = socket ?: throw IllegalStateException("WebSocket is not connected")
        if (state.value != SocketState.CONNECTED) {
            throw IllegalStateException("WebSocket is not connected")
        }

        val id = sequence.getAndIncrement()
        val reply = CompletableDeferred<JsonElement?>()
        pending[id] = reply
        val frame = buildJsonObject {
            put("type", "call")
            put("id", id)
            put("method", method)
            put("params", params)
            put("timeoutMs", timeoutMs)
        }

        if (!ws.send(frame.toString())) {
            pending.remove(id)
            throw IllegalStateException("failed to send $method")
        }

        return try {
            withTimeout(timeoutMs + 2_000) { reply.await() }
        } finally {
            pending.remove(id)
        }
    }

    fun respond(id: JsonPrimitive, result: JsonObject? = null, error: JsonObject? = null): Boolean {
        val ws = socket ?: return false
        val frame = buildJsonObject {
            put("type", "respond")
            put("id", id)
            if (error != null) put("error", error)
            else put("result", result ?: JsonObject(emptyMap()))
        }
        return ws.send(frame.toString())
    }

    @Synchronized
    override fun close() {
        generation.incrementAndGet()
        incoming.close()
        socket?.close(1000, "client closed")
        socket?.cancel()
        socket = null
        failPending(IllegalStateException("client closed"))
        _state.value = SocketState.DISCONNECTED
    }

    private fun parseMessage(text: String, emit: (BridgeMessage) -> Unit) {
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        fun field(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull
        val type = field("type") ?: return
        when (type) {
            "result" -> {
                val id = obj.long("id") ?: return
                pending[id]?.complete(obj["result"])
                emit(BridgeMessage.Result(id, obj["result"]))
            }

            "error" -> {
                val id = obj.long("id")
                val message = field("message") ?: "bridge error"
                if (id != null) pending.remove(id)?.completeExceptionally(IllegalStateException(message))
                emit(BridgeMessage.Error(id, message, obj["data"]))
            }

            "note" -> {
                val method = field("method") ?: return
                emit(BridgeMessage.Note(method, obj["params"]?.asObject() ?: JsonObject(emptyMap())))
            }

            "request" -> {
                val id = obj["id"] as? JsonPrimitive ?: return
                if (!id.isString && id.longOrNull == null) return
                val method = field("method") ?: return
                emit(
                    BridgeMessage.Request(id, method, obj["params"]?.asObject() ?: JsonObject(emptyMap())),
                )
            }

            "bridge" -> {
                emit(
                    BridgeMessage.Bridge(
                        state = field("state") ?: "unknown",
                        pid = obj.long("pid"),
                        cwd = field("cwd"),
                        code = obj.int("code"),
                        signal = field("signal"),
                    ),
                )
            }
        }
    }

    private fun failPending(error: Throwable) {
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
    }

    private fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.intOrNull

    private fun JsonElement.asObject(): JsonObject? = this as? JsonObject

    companion object {
        fun toWebSocketUrl(endpoint: String): String {
            val trimmed = endpoint.trim().ifEmpty { "http://127.0.0.1:8787" }
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val base = withScheme
                .replaceFirst(Regex("^https://"), "wss://")
                .replaceFirst(Regex("^http://"), "ws://")
            val withoutTrailingSlash = base.trimEnd('/')
            return if (withoutTrailingSlash.endsWith("/ws")) {
                withoutTrailingSlash
            } else {
                "$withoutTrailingSlash/ws"
            }
        }
    }
}
