package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.text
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
    private val saveThread: (String, String?) -> Unit,
    private val onReady: () -> Unit,
    private val onEvent: (CodexEvent) -> Unit,
    private val backoff: (Int) -> Long = ::retryDelayMs,
    private val loadChoices: (String) -> Map<String, ThreadChoice> = { emptyMap() },
    private val saveChoice: (String, String, ThreadChoice?) -> Unit = { _, _, _ -> },
    private val onSessionEvent: (CodexEvent) -> Unit = {},
    private val onInvalidated: () -> Unit = {},
    private val onSelected: (ConversationState) -> Unit = {},
    private val onCreated: (CodexAction.ThreadSelected) -> Unit = {},
    private val onRemoved: (String) -> Unit = {},
    private val isThreadInFlight: (String) -> Boolean = { false },
    private val onTurnSelected: (CodexAction.TurnSelected) -> Unit = {},
) {
    private val backend = SupervisorJob(owner.coroutineContext[Job])
    val scope = CoroutineScope(owner.coroutineContext + backend)
    val chat = ChatApi(client::call)
    private var timer: Job? = null
    private var handshake: Job? = null
    private var opening: ThreadSync? = null
    private var removedDuringList: MutableSet<String>? = null
    private var removedDuringStart: MutableSet<String>? = null
    // Only inactive endpoints live here. Never persist conversation metadata to disk.
    private val pendingByEndpoint = mutableMapOf<String, List<ThreadSummary>>()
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
        val sameEndpoint = previous.endpoint == normalized
        if (!sameEndpoint && previous.newThreads.isNotEmpty()) {
            pendingByEndpoint[previous.endpoint] = previous.newThreads
        }
        val checked = if (sameEndpoint) previous.checkedThreads else emptySet()
        val retained = previous.threads.filter { it.id in checked }
        state.value = ConversationState(
            endpoint = normalized,
            connection = ConnectionStatus.CONNECTING,
            deliveryUncertain = previous.deliveryUncertain,
            threadChoices = loadChoices(normalized),
            newThreads = if (sameEndpoint) previous.newThreads else pendingByEndpoint.remove(normalized).orEmpty(),
            checkedThreads = checked,
            threads = retained,
            retainedThreadIds = retained.mapTo(mutableSetOf()) { it.id },
            threadFailures = previous.threadFailures.filterKeys { it in checked },
        )
        handshake = scope.launch {
            delay(15_000)
            lost("连接超时，请检查 Termux 中的 app-server 和端口", true)
        }
    }

    private fun abandonSocket() {
        onInvalidated()
        timer?.cancel()
        timer = null
        backend.cancelChildren()
        opening = null
        removedDuringList = null
        removedDuringStart = null
        client.disconnect()
    }

    fun disconnect() {
        val uncertain = sending || state.value.deliveryUncertain
        abandonSocket()
        token = null
        sending = false
        state.value = ConversationState(
            endpoint = state.value.endpoint, deliveryUncertain = uncertain || state.value.deliveryUncertain,
            newThreads = state.value.newThreads,
        )
    }

    private fun lost(reason: String, retryable: Boolean) {
        val uncertain = sending || state.value.deliveryUncertain
        abandonSocket()
        sending = false
        val retry = retryable && attempts < MAX_RETRIES
        if (!retry) token = null
        state.update {
            CodexReducer.reduce(it, CodexAction.ConnectionLost(reason)).copy(
                deliveryUncertain = uncertain || it.deliveryUncertain,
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
                // These notifications may also describe a descendant of the
                // requested thread, not just the currently displayed thread.
                if (event.method == "thread/archived" || event.method == "thread/deleted") {
                    val id = event.params.text("threadId") ?: return
                    removed(id, if (event.method == "thread/deleted") ThreadOperation.DELETE
                        else ThreadOperation.ARCHIVE)
                    onSessionEvent(event)
                    return
                }
                // Only the opening thread (and unscoped sync traffic) needs
                // reconciliation. Other threads must keep their live observers.
                val sync = opening
                if (state.value.connection == ConnectionStatus.CONNECTED &&
                    (sync == null || event.threadId != null && event.threadId != sync.threadId)) {
                    onSessionEvent(event)
                }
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

    suspend fun start(options: ConversationState = state.value, background: Boolean = false): String {
        val current = state.value
        check(current.connection == ConnectionStatus.CONNECTED && !current.creatingThread &&
            !current.batchRunning && !current.pendingChoice) {
            "暂时无法新建会话，请稍后重试"
        }
        val removed = mutableSetOf<String>()
        removedDuringStart = removed
        state.value = current.copy(creatingThread = true)
        try {
            val selection = chat.start(options)
            currentCoroutineContext().ensureActive()
            check(removedDuringStart === removed && selection.threadId !in removed) { "新建会话已移除" }
            if (background) {
                val created = selection.createdThread
                state.update {
                    if (created == null || it.allThreads.any { thread -> thread.id == created.id }) it
                    else it.copy(newThreads = listOf(created) + it.newThreads)
                }
                selection.model?.let {
                    rememberChoice(selection.threadId, ThreadChoice(it, selection.effort))
                }
            } else select(selection)
            onCreated(selection)
            return selection.threadId
        } finally {
            if (removedDuringStart === removed) {
                removedDuringStart = null
                state.update { it.copy(creatingThread = false) }
            }
        }
    }

    fun select(selection: CodexAction.ThreadSelected) {
        reduce(selection)
        saveThread(state.value.endpoint, selection.threadId)
        selection.model?.let { configure(selection.threadId, ThreadChoice(it, selection.effort)) }
        onSelected(state.value)
    }

    private fun rememberChoice(id: String?, choice: ThreadChoice, updateSelection: Boolean = false) {
        val current = state.value
        val validated = choice.availableIn(current.models) ?: return
        if (choice.effort != null && choice.effort != validated.effort) return
        if (id != null) saveChoice(current.endpoint, id, validated)
        state.update {
            val updated = if (id == null) it else it.copy(threadChoices = it.threadChoices + (id to validated))
            if (updateSelection && it.threadId == id) updated.copy(model = validated.model, effort = validated.effort)
            else updated
        }
    }

    fun configure(id: String?, choice: ThreadChoice) {
        rememberChoice(id, choice, updateSelection = true)
    }

    private fun removed(id: String, operation: ThreadOperation) {
        // A late page or resume must not put an already removed thread back.
        if (opening?.threadId == id) opening = null
        removedDuringList?.add(id)
        removedDuringStart?.add(id)
        val current = state.value
        if (recentThread(current.endpoint) == id) saveThread(current.endpoint, null)
        if (operation == ThreadOperation.DELETE && id in current.threadChoices) {
            saveChoice(current.endpoint, id, null)
        }
        reduce(CodexAction.ThreadRemoved(id, operation))
        onRemoved(id)
    }

    suspend fun loadThreads(cursor: String?) {
        // Only filter the in-flight page. A later refresh can show unarchived threads.
        val removed = mutableSetOf<String>()
        removedDuringList = removed
        try {
            val page = chat.threads(cursor)
            currentCoroutineContext().ensureActive()
            if (removedDuringList === removed) {
                reduce(page.copy(threads = page.threads.filterNot { it.id in removed }))
            }
        } finally {
            if (removedDuringList === removed) removedDuringList = null
        }
    }

    fun checkThreads(ids: Set<String>) {
        val current = state.value
        if (!current.ready || current.loadingThreads) return
        val checked = ids.intersect(current.allThreads.map { it.id }.toSet())
        state.value = current.copy(
            checkedThreads = checked,
            threadFailures = current.threadFailures.filterKeys { it in checked },
        )
    }

    // Snapshot and lock the selection before launching: a second tap cannot
    // enqueue another request, even if the first response has not arrived.
    fun processChecked(operation: ThreadOperation, ids: Set<String>, refresh: () -> Unit) {
        val current = state.value
        if (!current.ready || current.loadingThreads || ids.isEmpty() || ids != current.checkedThreads) return
        val targets = current.allThreads.map { it.id }.filter { it in ids }.distinct()
        if (targets.size != ids.size) return
        state.value = current.copy(batchRunning = true, threadFailures = emptyMap(), connectionMessage = null)
        scope.launch {
            try {
                for (id in targets) {
                    ensureActive()
                    // A parent operation can have already removed this child.
                    if (id !in state.value.checkedThreads) continue
                    try {
                        removeThread(id, operation)
                    } catch (e: Exception) {
                        ensureActive()
                        if (e is SocketClosedException) return@launch
                        val reason = when (e) {
                            is TimeoutCancellationException -> "响应超时，请先刷新核对"
                            else -> e.message?.take(120) ?: "请刷新核对后重试"
                        }
                        state.update {
                            if (id !in it.checkedThreads) it else it.copy(
                                threadFailures = it.threadFailures + (id to "${operation.label}失败：$reason"),
                            )
                        }
                    }
                }
            } finally {
                if (client.state.value == SocketState.READY && coroutineContext[Job]?.isActive == true) {
                    state.update { it.copy(batchRunning = false) }
                    refresh()
                }
            }
        }
    }

    suspend fun removeThread(id: String, operation: ThreadOperation) {
        val current = state.value
        check(!isThreadInFlight(id)) { "请先结束目标会话并核对发送结果" }
        check(current.threadId != id || !current.busy && !current.deliveryUncertain && !sending) {
            "请先结束回合并核对发送结果"
        }
        chat.removeThread(id, operation)
        currentCoroutineContext().ensureActive()
        removed(id, operation)
    }

    suspend fun resume(id: String, cwd: String? = null) {
        val sync = ThreadSync(id)
        opening = sync
        try {
            val selected = chat.open(id, preview = false)
            currentCoroutineContext().ensureActive()
            check(opening === sync) { "会话已移除或切换，请重新选择" }
            state.update { sync.restore(it, selected.copy(cwd = selected.cwd ?: cwd)) }
            saveThread(state.value.endpoint, id)
            onSelected(state.value)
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
            (current.busy || !current.pendingChoice) &&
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
        onTurnSelected(sent)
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
