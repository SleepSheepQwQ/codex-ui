package dev.codexui.state

import android.app.Application
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.string
import dev.codexui.domain.threadCwd
import dev.codexui.domain.toPluginContext
import dev.codexui.plugin.PluginCallPolicy
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.PluginEventHub
import dev.codexui.plugin.PluginHost
import dev.codexui.plugin.PluginRuntime
import dev.codexui.plugin.PluginStore
import dev.codexui.plugin.SharedPreferencesPluginStore
import dev.codexui.transport.CodexWebSocketClient
import dev.codexui.transport.SocketState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class CodexViewModel(
    application: Application,
    private val client: CodexWebSocketClient = CodexWebSocketClient(),
    private val pluginStore: PluginStore = SharedPreferencesPluginStore(application),
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application,
        CodexWebSocketClient(),
        SharedPreferencesPluginStore(application),
    )

    private val preferences = application.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(
        ConversationState(
            endpoint = preferences.getString(ENDPOINT_KEY, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: ConversationState().endpoint,
        ),
    )
    val state: StateFlow<ConversationState> = _state.asStateFlow()

    private val choices = application.getSharedPreferences("thread_choices", Context.MODE_PRIVATE)
    private fun choicePrefix(endpoint: String) = "${endpoint.length}:$endpoint:"

    private val connection = ConnectionSession(
        viewModelScope, client, _state,
        recentThread = { preferences.getString("lastThread:$it", null) },
        saveThread = { endpoint, id -> preferences.edit().putString("lastThread:$endpoint", id).apply() },
        onReady = ::loadBackend,
        onEvent = ::notifyPlugins,
        loadChoices = { endpoint ->
            val prefix = choicePrefix(endpoint)
            choices.all.mapNotNull { (key, raw) ->
                if (!key.startsWith(prefix) || raw !is String) return@mapNotNull null
                val choice = runCatching { Json.decodeFromString(ThreadChoice.serializer(), raw) }
                    .getOrNull() ?: return@mapNotNull null
                key.removePrefix(prefix) to choice
            }.toMap()
        },
        saveChoice = { endpoint, id, choice ->
            val raw = choice?.let { Json.encodeToString(ThreadChoice.serializer(), it) }
            choices.edit().putString(choicePrefix(endpoint) + id, raw).apply()
        },
    )
    private val session = connection.scope
    private val chat = connection.chat
    private var threadListJob: Job? = null
    private var historyJob: Job? = null
    private val runtime = PluginRuntime()
    private val _plugins = MutableStateFlow(pluginStore.load())
    val plugins: StateFlow<List<PluginDefinition>> = _plugins.asStateFlow()
    private val _pluginLogs = MutableStateFlow<List<String>>(emptyList())
    val pluginLogs: StateFlow<List<String>> = _pluginLogs.asStateFlow()
    private val pluginEventHub = PluginEventHub()
    private var pluginConnection = 0L
    private val pluginJobs = mutableMapOf<String, Job>()
    private val _runningPlugins = MutableStateFlow<Set<String>>(emptySet())
    val runningPlugins = _runningPlugins.asStateFlow()
    private val pluginData = mutableMapOf<String, MutableMap<String, Any?>>()
    private val pluginStop = mutableSetOf<String>()

    fun connect(endpoint: String = state.value.endpoint, bearerToken: String? = null) =
        connection.connect(endpoint, bearerToken)

    fun disconnect() = connection.disconnect()
    fun setForeground(active: Boolean) = connection.setForeground(active)
    fun confirmDeliveryChecked() = connection.confirmDeliveryChecked()

    private fun submit(action: suspend () -> Unit) {
        if (!state.value.ready) return
        _state.update { it.copy(submitting = true, connectionMessage = null) }
        session.launch {
            try {
                action()
            } catch (e: Exception) {
                ensureActive()
                reduce(CodexAction.Error(e.message ?: "请求失败"))
            } finally {
                if (isActive) _state.update { it.copy(submitting = false, awaitingTurn = false) }
            }
        }
    }

    fun selectModel(modelId: String) {
        val option = state.value.models.firstOrNull { it.id == modelId } ?: return
        configureThread(state.value.threadId, ThreadChoice(modelId, option.defaultEffort))
    }

    fun selectEffort(effort: String?) {
        val model = state.value.models.firstOrNull { it.id == state.value.model } ?: return
        if (effort != null && effort !in model.supportedEfforts) return
        configureThread(state.value.threadId, ThreadChoice(model.id, effort))
    }

    fun configureThread(id: String?, choice: ThreadChoice) {
        val current = state.value
        if (!current.ready || id != current.threadId && current.allThreads.none { it.id == id }) return
        connection.configure(id, choice)
    }

    fun checkThreads(ids: Set<String>) = connection.checkThreads(ids)

    fun processChecked(operation: ThreadOperation, ids: Set<String>) =
        connection.processChecked(operation, ids, ::refreshThreads)

    fun send(text: String, onSent: () -> Unit) {
        val message = text.trim()
        if (message.isEmpty() || !state.value.canSend) return
        submit {
            if (state.value.threadId == null) startThread()
            connection.send(message, onSent)
        }
    }

    fun interrupt() {
        val current = state.value
        if (current.threadId == null || current.turnId == null) return
        submit { chat.interrupt(current) }
    }

    fun respond(request: ServerRequest, approved: Boolean) {
        reply(request) { client.decide(request, approved) }
    }

    fun answer(request: ServerRequest, answers: Map<String, String>) {
        reply(request) { client.answer(request, answers) }
    }

    fun savePlugin(plugin: PluginDefinition) {
        val next = _plugins.value.map { if (it.id == plugin.id) plugin else it }
            .ifEmpty { listOf(plugin) }
        _plugins.value = if (next.any { it.id == plugin.id }) next else next + plugin
        pluginStore.save(_plugins.value)
    }

    fun addPlugin(): String {
        val id = "plugin-" + System.currentTimeMillis().toString(36)
        savePlugin(
            PluginDefinition(
                id = id,
                name = "新插件",
                code = "api.log(\"剩余 \" + ctx.free);\nreturn ctx.free;",
            ),
        )
        return id
    }

    fun deletePlugin(id: String) {
        stopPlugin(id)
        pluginData.remove(id)
        _plugins.value = _plugins.value.filterNot { it.id == id }
        pluginStore.save(_plugins.value)
    }

    fun resetPlugins() {
        pluginJobs.keys.toList().forEach(::stopPlugin)
        pluginStop.clear()
        pluginData.clear()
        _plugins.value = pluginStore.reset()
    }

    fun runPlugin(plugin: PluginDefinition) {
        startPlugin(plugin, null)
    }

    fun stopPlugin(id: String) {
        pluginStop += id
        pluginJobs.remove(id)?.cancel()
        _runningPlugins.value = pluginJobs.keys.toSet()
    }

    private fun reply(request: ServerRequest, send: () -> Boolean) {
        if (state.value.requests.none { it === request }) return
        if (send()) {
            reduce(CodexAction.RequestResolved(request.id))
        } else {
            _state.update { it.copy(connectionMessage = "未发送回复，请核对请求是否已更新或结束。") }
        }
    }

    fun newThread() {
        submit { startThread() }
    }

    override fun onCleared() {
        connection.disconnect()
        client.close()
        super.onCleared()
    }

    fun refreshThreads() = loadThreads(null)

    fun moreThreads() {
        if (state.value.loadingThreads) return
        loadThreads(state.value.threadsCursor ?: return)
    }

    private fun loadThreads(cursor: String?) {
        if (state.value.connection != ConnectionStatus.CONNECTED || state.value.batchRunning) return
        threadListJob?.cancel()
        _state.update { it.copy(loadingThreads = true) }
        threadListJob = session.launch {
            try {
                connection.loadThreads(cursor)
            } catch (e: Exception) {
                ensureActive()
                _state.update { it.copy(loadingThreads = false) }
                reduce(CodexAction.Error("读取会话失败：${e.message}"))
            }
        }
    }

    fun previewThread(thread: ThreadSummary, onLoaded: (ConversationState) -> Unit) {
        submit {
            val snapshot = chat.open(thread.id, preview = true)
            check(state.value.allThreads.any { it.id == thread.id }) { "会话已移除，请重新选择" }
            onLoaded(CodexReducer.reduce(ConversationState(), snapshot))
        }
    }

    fun resumeThread(thread: ThreadSummary, onLoaded: () -> Unit) {
        submit {
            val current = state.value
            check(current.allThreads.any { it.id == thread.id }) { "会话已移除，请重新选择" }
            if (thread.id == current.threadId && !current.resumeFailed) {
                onLoaded()
                return@submit
            }
            try {
                connection.resume(thread.id, thread.cwd)
            } catch (e: Exception) {
                if (state.value.newThreads.any { it.id == thread.id }) {
                    throw IllegalStateException("新对话暂时无法恢复，草稿已保留，请稍后重试。", e)
                }
                throw e
            }
            historyJob?.cancel()
            onLoaded()
        }
    }

    fun olderTurns() {
        val current = state.value
        val threadId = current.threadId ?: return
        val cursor = current.historyCursor ?: return
        if (!current.ready || current.loadingHistory) return
        _state.update { it.copy(loadingHistory = true, connectionMessage = null) }
        historyJob = session.launch {
            try {
                val page = chat.history(threadId, cursor)
                reduce(CodexAction.OlderTurns(threadId, cursor, page.rows, page.next))
            } catch (e: Exception) {
                ensureActive()
                if (state.value.threadId != threadId || state.value.historyCursor != cursor) return@launch
                _state.update { it.copy(loadingHistory = false) }
                reduce(CodexAction.Error("加载更早回合失败：${e.message}"))
            }
        }
    }

    private suspend fun startThread(options: ConversationState = state.value): String {
        val id = connection.start(options)
        historyJob?.cancel()
        refreshThreads()
        return id
    }

    private fun loadBackend() {
        pluginConnection++
        pluginEventHub.begin(pluginConnection)
        preferences.edit().putString(ENDPOINT_KEY, state.value.endpoint).apply()
        refreshThreads()
        refreshModels()
    }

    fun refreshModels() {
        if (state.value.connection != ConnectionStatus.CONNECTED || state.value.loadingModels) return
        _state.update { it.copy(loadingModels = true) }
        session.launch {
            try {
                reduce(CodexAction.ModelsLoaded(chat.models()))
            } catch (e: Exception) {
                ensureActive()
                reduce(CodexAction.Error("读取模型失败：${e.message}"))
            } finally {
                if (isActive) _state.update { it.copy(loadingModels = false) }
            }
        }
    }

    private fun notifyPlugins(event: CodexEvent) {
        if (!connection.foreground || client.state.value != SocketState.READY ||
            state.value.connection != ConnectionStatus.CONNECTED ||
            state.value.deliveryUncertain || state.value.resumeFailed) return
        val record = pluginEventHub.emit(
            connection = pluginConnection,
            event = event,
            threadId = state.value.threadId ?: event.threadId,
            turnId = event.turnId() ?: state.value.turnId,
        )
        firePlugins(event, record?.sequence ?: pluginEventHub.cursor())
    }

    private fun firePlugins(event: CodexEvent, cursor: Long) {
        _plugins.value
            .filter { it.enabled && it.trigger == event.method }
            .forEach { startPlugin(it, event, cursor) }
    }

    private fun startPlugin(
        plugin: PluginDefinition,
        event: CodexEvent?,
        cursor: Long = pluginEventHub.cursor(),
    ) {
        if (event == null && (!state.value.ready || state.value.deliveryUncertain || state.value.resumeFailed)) {
            pluginLog("请先连接并核对目标会话，再运行插件。")
            return
        }
        if (pluginJobs[plugin.id]?.isActive == true) return
        pluginStop -= plugin.id
        val connectionId = pluginConnection
        // Register before starting: a short script can finish inline on Main.immediate.
        val job = session.launch(start = CoroutineStart.LAZY) {
            try {
                val check = runtime.check(plugin.code)
                if (!check.ok) {
                    pluginLog("${plugin.name}：${check.error}")
                    return@launch
                }
                val result = withTimeout(300_000) {
                    runtime.run(plugin.code, pluginHost(event, plugin.id, connectionId, cursor))
                }
                pluginLog("${plugin.name} → ${result ?: "null"}")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pluginLog("${plugin.name} 失败：${e.message ?: "未知错误"}")
            }
        }
        pluginJobs[plugin.id] = job
        _runningPlugins.value = pluginJobs.keys.toSet()
        job.invokeOnCompletion {
            if (pluginJobs[plugin.id] === job) {
                pluginJobs.remove(plugin.id)
                pluginStop -= plugin.id
                _runningPlugins.value = pluginJobs.keys.toSet()
            }
        }
        job.start()
    }

    private fun pluginLog(message: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $message"
        _pluginLogs.update { (it + line).takeLast(300) }
    }

    private fun pluginHost(
        event: CodexEvent?,
        pluginId: String,
        connection: Long,
        startCursor: Long,
    ): PluginHost =
        object : PluginHost {
            private val triggerEvent = event
            private var cursor = startCursor
            private var waitThreadId = state.value.threadId
            private var waitTurnId = state.value.turnId
            override val context get() = state.value.toPluginContext(triggerEvent)
            override val event get() = triggerEvent

            override fun log(message: String) {
                pluginLog("$pluginId: $message")
            }

            override fun toast(message: String) {
                pluginLog("$pluginId 提示：$message")
                Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()
            }

            override suspend fun sleep(milliseconds: Long) {
                delay(milliseconds.coerceIn(0, 60_000))
            }

            override suspend fun send(text: String, options: Map<String, Any?>): Any? =
                pluginSend(text, options).also {
                    waitThreadId = options["threadId"]?.toString() ?: state.value.threadId
                    waitTurnId = it?.toString()
                    pluginLog("$pluginId：发送消息（${text.length} 字）")
                }

            override suspend fun wait(method: String, timeoutMs: Long): Any? {
                val next = pluginEventHub.await(
                    connection = connection,
                    threadId = waitThreadId,
                    turnId = waitTurnId,
                    method = method,
                    afterSequence = cursor,
                    timeoutMs = timeoutMs.coerceIn(1, 300_000),
                )
                cursor = next.sequence
                return mapOf(
                    "method" to next.event.method,
                    "params" to jsonToAny(next.event.params),
                )
            }

            override suspend fun newThread(options: Map<String, Any?>): Any? =
                pluginNewThread(options).also {
                    waitThreadId = it
                    waitTurnId = null
                    pluginLog("$pluginId：新建会话 $it")
                }

            override suspend fun archive(threadId: String?): Any? {
                val id = threadId ?: state.value.threadId ?: return false
                this@CodexViewModel.connection.removeThread(id, ThreadOperation.ARCHIVE)
                pluginLog("$pluginId：已归档 $id")
                return true
            }

            override suspend fun remove(threadId: String?): Any? {
                val id = threadId ?: error("要删哪个会话？")
                this@CodexViewModel.connection.removeThread(id, ThreadOperation.DELETE)
                pluginLog("$pluginId：已删除 $id")
                refreshThreads()
                return true
            }

            override suspend fun interrupt(): Any? {
                val current = state.value
                val threadId = current.threadId ?: return false
                val turnId = current.turnId ?: return false
                pluginLog("$pluginId：中断回合 $turnId")
                client.call(
                    "turn/interrupt",
                    buildJsonObject {
                        put("threadId", threadId)
                        put("turnId", turnId)
                    },
                )
                return true
            }

            override suspend fun list(options: Map<String, Any?>): Any? {
                val params = pluginParams("thread/list", options)
                val result = client.call("thread/list", params)
                val rows = when (result) {
                    is JsonArray -> result
                    is JsonObject -> result["data"] ?: result["threads"]
                    else -> null
                }
                return (rows as? JsonArray).orEmpty().mapNotNull {
                    val row = it as? JsonObject ?: return@mapNotNull null
                    mapOf(
                        "id" to row.string("id"),
                        "name" to row.string("name"),
                        "preview" to row.string("preview"),
                        "cwd" to row.threadCwd(),
                        "updatedAt" to (
                            (row["updatedAt"] as? JsonPrimitive)?.longOrNull
                                ?: (row["recencyAt"] as? JsonPrimitive)?.longOrNull
                            ),
                    )
                }
            }

            override suspend fun read(threadId: String?): Any? {
                val id = threadId ?: state.value.threadId ?: return null
                val result = client.call(
                    "thread/read",
                    buildJsonObject {
                        put("threadId", id)
                        put("includeTurns", false)
                    },
                ) as? JsonObject ?: return null
                val thread = result["thread"] as? JsonObject ?: return null
                return mapOf(
                    "id" to thread.string("id"),
                    "name" to thread.string("name"),
                    "cwd" to thread.threadCwd(),
                )
            }

            override suspend fun call(method: String, params: Map<String, Any?>): Any? {
                val safe = pluginParams(method, params)
                pluginLog("$pluginId：调用 $method")
                return jsonToAny(client.call(method, safe))
            }

            override fun get(key: String): Any? = pluginData[pluginId]?.get(key)

            override fun set(key: String, value: Any?) {
                pluginData.getOrPut(pluginId) { mutableMapOf() }[key] = value
            }

            override fun stop() {
                pluginStop += pluginId
            }

            override fun isStopped(): Boolean = pluginId in pluginStop
        }

    private suspend fun pluginSend(text: String, options: Map<String, Any?>): Any? {
        val current = state.value
        val requestedThread = options["threadId"]?.toString()
        val threadId = requestedThread ?: current.threadId ?: pluginNewThread(emptyMap())
        val steer = requestedThread == null && current.turnId != null && current.busy
        check(steer || !current.pendingChoice || options["model"] != null) { "请先核对会话模型" }
        val params = buildJsonObject {
            put("threadId", threadId)
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            })
            if (steer) put("expectedTurnId", current.turnId)
            else {
                options["model"]?.toString()?.let { put("model", it) }
                    ?: current.model?.let { put("model", it) }
                options["effort"]?.toString()?.let { put("effort", it) }
                    ?: current.effort?.let { put("effort", it) }
            }
        }
        val method = if (steer) "turn/steer" else "turn/start"
        val result = client.call(method, params) as? JsonObject
        val turnId = result?.responseTurnId()
        turnId?.let { reduce(CodexAction.TurnSelected(it, threadId)) }
        return turnId
    }

    private suspend fun pluginNewThread(options: Map<String, Any?>): String {
        val current = state.value
        check(current.ready) { "请等当前操作完成后再新建会话" }
        val model = options["model"]?.toString() ?: current.model
        return startThread(current.copy(
            cwd = options["cwd"]?.toString() ?: current.cwd,
            model = model,
            effort = options["effort"]?.toString() ?: current.effort.takeIf { model == current.model },
        ))
    }

    private fun jsonToAny(element: JsonElement?): Any? = when (element) {
        null, JsonNull -> null
        is JsonPrimitive -> element.booleanOrNull ?: element.longOrNull ?: element.doubleOrNull
            ?: element.contentOrNull
        is JsonArray -> element.map(::jsonToAny)
        is JsonObject -> element.mapValues { jsonToAny(it.value) }
    }

    private fun anyToJsonObject(values: Map<String, Any?>): JsonObject = buildJsonObject {
        values.forEach { (key, value) -> put(key, anyToJson(value)) }
    }

    private fun anyToJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject {
            value.forEach { (key, item) -> put(key.toString(), anyToJson(item)) }
        }
        is Iterable<*> -> kotlinx.serialization.json.JsonArray(value.map(::anyToJson))
        else -> JsonPrimitive(value.toString())
    }

    private companion object {
        const val PREFERENCES = "codexui"
        const val ENDPOINT_KEY = "endpoint"
    }

    private fun pluginParams(method: String, values: Map<String, Any?>): JsonObject {
        PluginCallPolicy.validate(method, values.keys)
        return anyToJsonObject(values)
    }

    private fun reduce(action: CodexAction) {
        _state.update { CodexReducer.reduce(it, action) }
        if (action is CodexAction.Error) {
            val event = CodexEvent(
                "error",
                buildJsonObject { put("message", action.message) },
            )
            notifyPlugins(event)
        }
    }

    private fun JsonObject.responseTurnId(): String? =
        string("turnId") ?: (this["turn"] as? JsonObject)?.string("id")

    private fun CodexEvent.turnId(): String? =
        params.string("turnId") ?: (params["turn"] as? JsonObject)?.string("id")
}
