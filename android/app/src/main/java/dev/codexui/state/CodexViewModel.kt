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
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.answerResult
import dev.codexui.domain.approvalMethods
import dev.codexui.domain.string
import dev.codexui.domain.threadCwd
import dev.codexui.domain.threadSelection
import dev.codexui.domain.toPluginContext
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.PluginHost
import dev.codexui.plugin.PluginRuntime
import dev.codexui.plugin.PluginStore
import dev.codexui.plugin.SharedPreferencesPluginStore
import dev.codexui.transport.BridgeMessage
import dev.codexui.transport.CodexWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.channels.BufferOverflow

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

    private val backend = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val session = CoroutineScope(viewModelScope.coroutineContext + backend)
    private var handshake: Job? = null
    private val runtime = PluginRuntime()
    private val _plugins = MutableStateFlow(pluginStore.load())
    val plugins: StateFlow<List<PluginDefinition>> = _plugins.asStateFlow()
    private val _pluginLogs = MutableStateFlow<List<String>>(emptyList())
    val pluginLogs: StateFlow<List<String>> = _pluginLogs.asStateFlow()
    private val pluginEvents = MutableSharedFlow<CodexEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val pluginJobs = mutableMapOf<String, Job>()
    private val pluginData = mutableMapOf<String, Any?>()
    private val pluginStop = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            client.messages.collect { onMessage(it) }
        }
    }

    fun connect(endpoint: String = state.value.endpoint) {
        val normalized = endpoint.trim().ifEmpty { "http://127.0.0.1:8787" }
        preferences.edit().putString(ENDPOINT_KEY, normalized).apply()
        backend.cancelChildren()
        _state.value = ConversationState(endpoint = normalized, connection = ConnectionStatus.CONNECTING)
        try {
            client.connect(normalized)
            handshake = session.launch {
                delay(15_000)
                reduce(CodexAction.BridgeExited("等待桥启动超时"))
            }
        } catch (e: IllegalArgumentException) {
            reduce(CodexAction.BridgeExited("桥地址无效：${e.message}"))
        }
    }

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
                _state.update { it.copy(submitting = false) }
            }
        }
    }

    fun selectModel(modelId: String) {
        val option = state.value.models.firstOrNull { it.id == modelId } ?: return
        _state.update {
            it.copy(
                model = modelId,
                effort = option.defaultEffort,
            )
        }
    }

    fun selectEffort(effort: String?) {
        _state.update { it.copy(effort = effort) }
    }

    fun send(text: String, onSent: () -> Unit) {
        val message = text.trim()
        if (message.isEmpty() || (state.value.busy && state.value.turnId == null)) return
        submit {
            val threadId = state.value.threadId ?: startThread()
            val current = state.value
            val steer = current.turnId != null && current.busy
            val params = buildJsonObject {
                put("threadId", threadId)
                put("input", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", message)
                    })
                })
                if (steer) {
                    put("expectedTurnId", current.turnId)
                } else {
                    current.model?.let { put("model", it) }
                    current.effort?.let { put("effort", it) }
                    current.cwd?.let { put("cwd", it) }
                }
            }
            val result = client.call(if (steer) "turn/steer" else "turn/start", params)
            val turn = (result as? JsonObject)?.get("turn") as? JsonObject
            turn?.string("id")?.let { reduce(CodexAction.TurnSelected(it)) }
            onSent()
        }
    }

    fun interrupt() {
        val threadId = state.value.threadId ?: return
        val turnId = state.value.turnId ?: return
        submit {
            client.call(
                "turn/interrupt",
                buildJsonObject {
                    put("threadId", threadId)
                    put("turnId", turnId)
                },
            )
        }
    }

    fun respond(request: ServerRequest, approved: Boolean) {
        if (request.method !in approvalMethods) return
        val result = buildJsonObject {
            put("decision", if (approved) "accept" else "decline")
        }
        reply(request, result)
    }

    fun answer(request: ServerRequest, answers: Map<String, String>) {
        reply(request, request.answerResult(answers) ?: return)
    }

    fun rejectUnsupported(request: ServerRequest) {
        reply(request, error = buildJsonObject {
            put("code", -32601)
            put("message", "Unsupported server request: ${request.method}")
        })
    }

    fun savePlugin(plugin: PluginDefinition) {
        val next = _plugins.value.map { if (it.id == plugin.id) plugin else it }
            .ifEmpty { listOf(plugin) }
        _plugins.value = if (next.any { it.id == plugin.id }) next else next + plugin
        pluginStore.save(_plugins.value)
    }

    fun addPlugin() {
        val id = "plugin-" + System.currentTimeMillis().toString(36)
        savePlugin(
            PluginDefinition(
                id = id,
                name = "新插件",
                code = "api.log(\"剩余 \" + ctx.free);\\nreturn ctx.free;",
            ),
        )
    }

    fun deletePlugin(id: String) {
        stopPlugin(id)
        _plugins.value = _plugins.value.filterNot { it.id == id }
        pluginStore.save(_plugins.value)
    }

    fun resetPlugins() {
        pluginJobs.values.forEach { it.cancel() }
        pluginJobs.clear()
        pluginStop.clear()
        _plugins.value = pluginStore.reset()
    }

    fun runPlugin(plugin: PluginDefinition) {
        startPlugin(plugin, null)
    }

    fun stopPlugin(id: String) {
        pluginStop += id
        pluginJobs.remove(id)?.cancel()
    }

    private fun reply(request: ServerRequest, result: JsonObject? = null, error: JsonObject? = null) {
        if (request !in state.value.requests) return
        if (client.respond(request.id, result, error)) {
            reduce(CodexAction.RequestResolved(request.id))
        } else {
            reduce(CodexAction.Error("回复未送达，请检查连接"))
        }
    }

    fun newThread() {
        submit { startThread() }
    }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }

    private suspend fun initialize() {
        try {
            client.call(
                "initialize",
                buildJsonObject {
                    put("clientInfo", buildJsonObject {
                        put("name", "codex-ui-native")
                        put("version", "0.2.0")
                    })
                    put("capabilities", buildJsonObject {})
                },
                timeoutMs = 15_000,
            )
        } catch (e: Exception) {
            // Older bridges forward initialize on every WebSocket connection.
            if (!e.message.orEmpty().contains("already initialized", ignoreCase = true)) throw e
        }
        reduce(CodexAction.SocketStateChanged(ConnectionStatus.CONNECTED))
        refreshThreads()
        val modelsPayload = client.call("model/list", timeoutMs = 15_000)
        val models = when (modelsPayload) {
            is JsonArray -> modelsPayload
            is JsonObject -> (modelsPayload["data"] ?: modelsPayload["models"])
                as? JsonArray
            else -> null
        }?.mapNotNull(::modelOption).orEmpty()
        reduce(CodexAction.ModelsLoaded(models))
    }

    fun refreshThreads() {
        if (state.value.connection != ConnectionStatus.CONNECTED) return
        session.launch {
            runCatching {
                val result = client.call(
                    "thread/list",
                    buildJsonObject { put("limit", 100) },
                    timeoutMs = 15_000,
                )
                val rows = when (result) {
                    is JsonArray -> result
                    is JsonObject -> result["data"] ?: result["threads"]
                    else -> null
                }
                val threads = (rows as? JsonArray)?.mapNotNull(::threadSummary)
                    .orEmpty()
                    .distinctBy { it.id }
                reduce(CodexAction.ThreadsLoaded(threads))
            }.onFailure { error ->
                ensureActive()
                reduce(CodexAction.Error(error.message ?: "读取会话失败"))
            }
        }
    }

    fun resumeThread(thread: ThreadSummary) {
        submit {
            val result = client.call(
                "thread/resume",
                buildJsonObject { put("threadId", thread.id) },
                timeoutMs = 30_000,
            ) as? JsonObject ?: error("未返回会话")
            val selection = result.threadSelection(thread.id)
            val history = if ((result["thread"] as? JsonObject)?.get("turns") is JsonArray) {
                selection.turns
            } else {
                val snapshot = client.call("thread/read", buildJsonObject {
                    put("threadId", thread.id)
                    put("includeTurns", true)
                }) as? JsonObject ?: error("未返回历史记录")
                snapshot.threadSelection(thread.id).turns
            }
            reduce(selection.copy(turns = history, cwd = selection.cwd ?: thread.cwd))
        }
    }

    private suspend fun startThread(): String {
        val result = client.call(
            "thread/start",
            buildJsonObject {
                state.value.cwd?.let { put("cwd", it) }
                state.value.model?.let { put("model", it) }
                state.value.effort?.let {
                    put("config", buildJsonObject { put("model_reasoning_effort", it) })
                }
            },
        )
        val selection = (result as? JsonObject)?.threadSelection() ?: error("新建会话失败")
        reduce(selection.copy(cwd = selection.cwd ?: state.value.cwd))
        refreshThreads()
        return selection.threadId
    }

    private fun onMessage(message: BridgeMessage) {
        when (message) {
            is BridgeMessage.Note -> {
                val event = CodexEvent(message.method, message.params)
                reduce(CodexAction.Notification(event))
                pluginEvents.tryEmit(event)
                firePlugins(event)
            }

            is BridgeMessage.Request -> reduce(
                CodexAction.RequestReceived(
                    ServerRequest(message.id, message.method, message.params),
                ),
            )

            is BridgeMessage.Bridge -> when (message.state) {
                "pending" -> {
                    if (state.value.connection != ConnectionStatus.CONNECTED) {
                        reduce(CodexAction.SocketStateChanged(ConnectionStatus.CONNECTING))
                    }
                }
                "started" -> {
                    if (message.pid != null && message.pid == state.value.bridgePid) return
                    handshake?.cancel()
                    if (state.value.connection != ConnectionStatus.CONNECTING) {
                        backend.cancelChildren()
                        _state.value = ConversationState(endpoint = state.value.endpoint)
                    }
                    reduce(CodexAction.BridgeStarted(message.pid, message.cwd))
                    handshake = session.launch {
                        try {
                            initialize()
                        } catch (e: Exception) {
                            ensureActive()
                            if (state.value.connection == ConnectionStatus.CONNECTED) {
                                reduce(CodexAction.Error("读取模型失败：${e.message}"))
                            } else {
                                reduce(CodexAction.BridgeExited("初始化失败：${e.message}"))
                            }
                        }
                    }
                }
                "exited" -> {
                    backend.cancelChildren()
                    reduce(CodexAction.BridgeExited(
                        "Codex 后端已退出${message.code?.let { "（$it）" }.orEmpty()}",
                    ))
                }
            }

            is BridgeMessage.Closed -> {
                backend.cancelChildren()
                reduce(CodexAction.BridgeExited(message.reason))
            }
            is BridgeMessage.Error -> {
                if (message.id == null) {
                    reduce(CodexAction.Error(message.message))
                }
            }

            is BridgeMessage.Result -> Unit
        }
    }

    private fun firePlugins(event: CodexEvent) {
        _plugins.value
            .filter { it.enabled && it.trigger == event.method }
            .forEach { startPlugin(it, event) }
    }

    private fun startPlugin(plugin: PluginDefinition, event: CodexEvent?) {
        if (pluginJobs[plugin.id]?.isActive == true) return
        pluginStop -= plugin.id
        pluginJobs[plugin.id] = session.launch {
            try {
                val check = runtime.check(plugin.code)
                if (!check.ok) {
                    pluginLog("${plugin.name}：${check.error}")
                    return@launch
                }
                val result = withTimeout(300_000) {
                    runtime.run(plugin.code, pluginHost(event, plugin.id))
                }
                pluginLog("${plugin.name} → ${result ?: "null"}")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pluginLog("${plugin.name} 失败：${e.message ?: "未知错误"}")
            } finally {
                pluginJobs.remove(plugin.id)
                pluginStop -= plugin.id
            }
        }
    }

    private fun pluginLog(message: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $message"
        _pluginLogs.update { (it + line).takeLast(300) }
    }

    private fun pluginHost(event: CodexEvent?, pluginId: String): PluginHost =
        object : PluginHost {
            private val triggerEvent = event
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
                    pluginLog("$pluginId：发送消息（${text.length} 字）")
                }

            override suspend fun wait(method: String, timeoutMs: Long): Any? {
                val next = withTimeout(timeoutMs.coerceIn(1, 300_000)) {
                    pluginEvents.filter { it.method == method }.first()
                }
                return mapOf(
                    "method" to next.method,
                    "params" to jsonToAny(next.params),
                )
            }

            override suspend fun newThread(options: Map<String, Any?>): Any? =
                pluginNewThread(options).also {
                    pluginLog("$pluginId：新建会话 ${it ?: ""}")
                }

            override suspend fun archive(threadId: String?): Any? {
                val id = threadId ?: state.value.threadId ?: return false
                client.call("thread/archive", buildJsonObject { put("threadId", id) })
                pluginLog("$pluginId：已归档 $id")
                return true
            }

            override suspend fun remove(threadId: String?): Any? {
                val id = threadId ?: error("要删哪个会话？")
                client.call("thread/delete", buildJsonObject { put("threadId", id) })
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
                val params = anyToJsonObject(options)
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
                if (!PLUGIN_ALLOWED_CALL.matches(method)) {
                    error("不允许调用 $method（只开放会话/回合/模型/用量）")
                }
                pluginLog("$pluginId：调用 $method")
                return jsonToAny(client.call(method, anyToJsonObject(params)))
            }

            override fun get(key: String): Any? = pluginData[key]

            override fun set(key: String, value: Any?) {
                pluginData[key] = value
            }

            override fun stop() {
                pluginStop += pluginId
            }

            override fun isStopped(): Boolean = pluginId in pluginStop
        }

    private suspend fun pluginSend(text: String, options: Map<String, Any?>): Any? {
        val current = state.value
        val requestedThread = options["threadId"]?.toString()
        val threadId = requestedThread ?: current.threadId ?: pluginNewThread(emptyMap())?.toString()
            ?: error("还没有会话，先 await api.newThread()")
        val steer = requestedThread == null && current.turnId != null && current.busy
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
        val turnId = (result?.get("turn") as? JsonObject)?.string("id")
        turnId?.let { reduce(CodexAction.TurnSelected(it)) }
        return turnId
    }

    private suspend fun pluginNewThread(options: Map<String, Any?>): Any? {
        val result = client.call(
            "thread/start",
            buildJsonObject {
                options["cwd"]?.toString()?.let { put("cwd", it) }
                    ?: state.value.cwd?.let { put("cwd", it) }
                options["model"]?.toString()?.let { put("model", it) }
                    ?: state.value.model?.let { put("model", it) }
                options["effort"]?.toString()?.let {
                    put("config", buildJsonObject { put("model_reasoning_effort", it) })
                }
            },
        )
        val selection = (result as? JsonObject)?.threadSelection() ?: error("新建会话失败")
        reduce(selection.copy(cwd = selection.cwd ?: state.value.cwd))
        refreshThreads()
        return selection.threadId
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

        val PLUGIN_ALLOWED_CALL = Regex(
            "^(thread/(list|read|resume|start|fork|archive|unarchive|delete|turns/list|items/list|compact/start|name/set|goal/(get|set|clear))" +
                "|turn/(start|steer|interrupt)|model/list|modelProvider/list|account/(read|usage/read|rateLimits/read)|skills/list|hooks/list|mcpServerStatus/list)$",
        )
    }

    private fun reduce(action: CodexAction) {
        _state.update { CodexReducer.reduce(it, action) }
        if (action is CodexAction.Error) {
            val event = CodexEvent(
                "error",
                buildJsonObject { put("message", action.message) },
            )
            pluginEvents.tryEmit(event)
            firePlugins(event)
        }
    }

    private fun modelOption(element: JsonElement): ModelOption? {
        val obj = element as? JsonObject ?: return null
        val id = obj.string("id") ?: obj.string("model") ?: return null
        return ModelOption(
            id = id,
            displayName = obj.string("displayName") ?: id,
            isDefault = (obj["isDefault"] as? JsonPrimitive)?.contentOrNull?.toBoolean() == true,
            supportedEfforts = (obj["supportedReasoningEfforts"] as? JsonArray)
                ?.mapNotNull { effort ->
                    (effort as? JsonObject)?.string("reasoningEffort")
                        ?: (effort as? JsonPrimitive)?.contentOrNull
                }
                .orEmpty(),
            defaultEffort = obj.string("defaultReasoningEffort"),
        )
    }

    private fun threadSummary(element: JsonElement): ThreadSummary? {
        val obj = element as? JsonObject ?: return null
        val id = obj.string("id") ?: return null
        return ThreadSummary(
            id = id,
            name = obj.string("name"),
            preview = obj.string("preview"),
            cwd = obj.threadCwd(),
            updatedAt = (obj["updatedAt"] as? JsonPrimitive)?.longOrNull
                ?: (obj["recencyAt"] as? JsonPrimitive)?.longOrNull,
        )
    }
}
