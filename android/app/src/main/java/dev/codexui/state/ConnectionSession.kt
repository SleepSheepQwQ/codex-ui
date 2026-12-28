package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.transport.CodexMessage
import dev.codexui.transport.CodexWebSocketClient
import dev.codexui.transport.RpcException
import dev.codexui.transport.SocketClosedException
import dev.codexui.transport.SocketState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

internal fun retryDelayMs(attempt: Int): Long {
    val ceiling = minOf(30_000L, 1_000L shl attempt.coerceIn(0, 5))
    return Random.nextLong(ceiling / 2, ceiling + 1)
}

/** Single dispatcher (Main in the app). Only the collector and retry timer outlive a socket. */
internal class ConnectionSession(
    private val owner: CoroutineScope,
    private val client: CodexWebSocketClient,
    private val state: MutableStateFlow<ConversationState>,
    private val recentThread: (String) -> String?,
    private val saveThread: (String, String) -> Unit,
    private val onReady: () -> Unit,
    private val onEvent: (CodexEvent) -> Unit,
    private val backoff: (Int) -> Long = ::retryDelayMs,
) {
    private val backend = SupervisorJob(owner.coroutineContext[Job])
    val scope = CoroutineScope(owner.coroutineContext + backend)
    val chat = ChatApi(client::call)
    private var timer: Job? = null
    private var handshake: Job? = null
    private var opening: ThreadSync? = null
    private var attempts = 0
    private var token: String? = null
    private var sending = false
    var foreground = true
        private set

    init {
        owner.launch { client.messages.collect { onMessage(it) } }
    }

    private fun reduce(action: CodexAction) = state.update { CodexReducer.reduce(it, action) }

    fun connect(endpoint: String, bearerToken: String?) {
        if (state.value.connection !in setOf(ConnectionStatus.DISCONNECTED, ConnectionStatus.ERROR)) return
        attempts = 0
        token = bearerToken
        open(endpoint)
    }

    private fun open(endpoint: String) {
        val previous = state.value
        val normalized = try {
            client.connect(endpoint, token)
        } catch (e: IllegalArgumentException) {
            lost(e.message ?: "地址或令牌格式无效", false)
            return
        }
        state.value = ConversationState(
            endpoint = normalized,
            connection = ConnectionStatus.CONNECTING,
            deliveryUncertain = previous.deliveryUncertain,
        )
        handshake = scope.launch {
            delay(15_000)
            lost("连接超时，请检查 Termux 中的 app-server 和端口", true)
        }
    }

    private fun abandonSocket() {
        timer?.cancel()
        timer = null
        backend.cancelChildren()
        opening = null
        client.disconnect()
    }

    fun disconnect() {
        val uncertain = sending || state.value.deliveryUncertain
        abandonSocket()
        token = null
        sending = false
        state.value = ConversationState(endpoint = state.value.endpoint, deliveryUncertain = uncertain)
    }

    private fun lost(reason: String, retryable: Boolean) {
        val uncertain = sending || state.value.deliveryUncertain
        abandonSocket()
        sending = false
        val retry = retryable && attempts < MAX_RETRIES
        if (!retry) token = null
        state.update {
            CodexReducer.reduce(it, CodexAction.ConnectionLost(reason)).copy(
                deliveryUncertain = uncertain,
                connection = if (retry) ConnectionStatus.RECONNECTING else ConnectionStatus.ERROR,
                connectionMessage = if (retryable && !retry) "$reason。重试次数已达上限，请手动连接。" else reason,
            )
        }
        if (retry) schedule()
    }

    fun setForeground(active: Boolean) {
        if (active == foreground) return
        foreground = active
        if (!active) {
            timer?.cancel()
            timer = null
        } else if (state.value.connection == ConnectionStatus.RECONNECTING) {
            schedule()
        }
    }

    private fun schedule() {
        if (!foreground || timer?.isActive == true) return
        val wait = backoff(attempts)
        state.update { it.copy(connectionMessage =
            "连接中断，约 ${(wait + 999) / 1000} 秒后重试（${attempts + 1}/$MAX_RETRIES）") }
        timer = owner.launch {
            delay(wait)
            if (!foreground || state.value.connection != ConnectionStatus.RECONNECTING) return@launch
            attempts++
            open(state.value.endpoint)
        }
    }

    private fun onMessage(message: CodexMessage) {
        when (message) {
            is CodexMessage.Opened -> {
                handshake?.cancel()
                reduce(CodexAction.SocketStateChanged(ConnectionStatus.INITIALIZING))
                handshake = scope.launch { initialize() }
            }
            is CodexMessage.Closed -> lost(message.reason, message.retryable)
            is CodexMessage.Request -> reduce(CodexAction.RequestReceived(message.value))
            is CodexMessage.RequestExpired -> reduce(CodexAction.RequestResolved(message.id))
            is CodexMessage.Notification -> {
                val event = CodexEvent(message.method, message.params)
                if (event.method == "serverRequest/resolved") {
                    reduce(CodexAction.Notification(event))
                    return
                }
                opening?.record(event)
                if (state.value.connection != ConnectionStatus.CONNECTED) return
                if (event.threadId != null && event.threadId != state.value.threadId) return
                reduce(CodexAction.Notification(event))
                if (foreground && opening == null) onEvent(event)
            }
            is CodexMessage.ProtocolError -> lost(message.reason, false)
            is CodexMessage.Result -> Unit
        }
    }

    private suspend fun initialize() {
        try {
            client.call("initialize", buildJsonObject {
                put("clientInfo", buildJsonObject {
                    put("name", "codex-ui-native")
                    put("version", "0.2.0")
                })
                put("capabilities", buildJsonObject {})
            }, timeoutMs = 15_000)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is SocketClosedException) return // Closed carries auth/protocol versus network failure.
            val reason = when (e) {
                is TimeoutCancellationException -> "初始化超时，请确认端口运行的是 codex app-server"
                is RpcException -> "初始化被拒绝，请核对 CLI 版本和客户端配置"
                else -> "初始化失败，请检查协议版本"
            }
            lost(reason, e is TimeoutCancellationException)
            return
        }
        // A flapping backend must not reset the retry budget just by completing initialize.
        scope.launch {
            delay(30_000)
            attempts = 0
        }
        val target = recentThread(state.value.endpoint)?.takeIf { it.isNotBlank() }
        if (target == null) reduce(CodexAction.SocketStateChanged(ConnectionStatus.CONNECTED))
        else recover(target)
        if (client.state.value == SocketState.READY) onReady()
    }

    fun select(selection: CodexAction.ThreadSelected) {
        reduce(selection)
        saveThread(state.value.endpoint, selection.threadId)
    }

    suspend fun resume(id: String, cwd: String? = null) {
        val sync = ThreadSync(id)
        opening = sync
        try {
            val selected = chat.open(id, preview = false)
            currentCoroutineContext().ensureActive()
            state.update { sync.restore(it, selected.copy(cwd = selected.cwd ?: cwd)) }
            saveThread(state.value.endpoint, id)
        } finally {
            if (opening === sync) opening = null
        }
    }

    private suspend fun recover(id: String) {
        reduce(CodexAction.SocketStateChanged(ConnectionStatus.RESTORING))
        try {
            resume(id)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (client.state.value != SocketState.READY) return
            // Keep navigation available but never let Send implicitly create a replacement.
            state.update { it.copy(resumeFailed = true) }
        }
        if (client.state.value == SocketState.READY) {
            reduce(CodexAction.SocketStateChanged(ConnectionStatus.CONNECTED))
        }
    }

    /** A lost acknowledgement can mean the server has already acted. Never replay the RPC. */
    suspend fun send(text: String, onSent: () -> Unit) {
        val current = state.value
        check(!sending && !current.deliveryUncertain && !current.resumeFailed &&
            current.connection == ConnectionStatus.CONNECTED) { "请先核对目标会话" }
        val id = checkNotNull(current.threadId)
        state.update { it.copy(awaitingTurn = !it.busy) }
        sending = true
        val sent = try {
            chat.send(current, text)
        } catch (e: RpcException) {
            throw e // A definite rejection is not an ambiguous send.
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            state.update { it.copy(deliveryUncertain = true, awaitingTurn = false) }
            if (client.state.value == SocketState.READY) recover(id)
            return
        } finally {
            sending = false
        }
        currentCoroutineContext().ensureActive()
        reduce(sent)
        onSent()
    }

    fun confirmDeliveryChecked() {
        state.update { if (it.ready && !it.resumeFailed) it.copy(deliveryUncertain = false) else it }
    }

    private companion object {
        const val MAX_RETRIES = 6
    }
}
