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
import dev.codexui.plugin.PluginDataJson
import dev.codexui.plugin.PluginDataScope
import dev.codexui.plugin.PluginDataSnapshot
import dev.codexui.plugin.PluginDataStore
import dev.codexui.plugin.PluginDataStores
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.PluginEventHub
import dev.codexui.plugin.PluginEventRecord
import dev.codexui.plugin.PluginHost
import dev.codexui.plugin.PluginRuntime
import dev.codexui.plugin.PluginSessions
import dev.codexui.plugin.PluginStore
import dev.codexui.plugin.SharedPreferencesPluginStore
import dev.codexui.transport.CodexWebSocketClient
import dev.codexui.transport.SocketState
import dev.codexui.transport.RpcException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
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
    private val pluginDataStore: PluginDataStore = PluginDataStores.forApplication(application),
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
        onEvent = {},
        onSessionEvent = ::notifyPlugins,
        onInvalidated = ::invalidatePlugins,
        onSelected = { pluginSessions.selected(it) },
        onCreated = { pluginSessions.created(it) },
        onRemoved = {
            pluginSessions.removed(it)
            pluginEventHub.removeThread(it)
        },
        isThreadInFlight = { pluginSessions.inFlight(it) },
        onTurnSelected = { pluginSessions.sent(it) },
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
    private val goals = GoalApi(client::call)
    private val chatCommands = ChatCommandsApi(client::call)
    internal val commandConnection: Long get() = pluginConnection
    private var threadListJob: Job? = null
    private var historyJob: Job? = null
    private val runtime = PluginRuntime()
    private val _plugins = MutableStateFlow(pluginStore.load())
    val plugins: StateFlow<List<PluginDefinition>> = _plugins.asStateFlow()
    private val _pluginLogs = MutableStateFlow<List<String>>(emptyList())
    val pluginLogs: StateFlow<List<String>> = _pluginLogs.asStateFlow()
    private val pluginEventHub = PluginEventHub()
    private val pluginSessions = PluginSessions()
    private var pluginConnection = 0L
    private val pluginJobs = mutableMapOf<Pair<String, String?>, Job>()
    private val pluginRuns = mutableMapOf<Pair<String, String?>, Any>()
    private val pluginStop = mutableSetOf<Pair<String, String?>>()

    fun connect(endpoint: String = state.value.endpoint, bearerToken: String? = null) =
        connection.connect(endpoint, bearerToken)

    fun disconnect() = connection.disconnect()
    fun setForeground(active: Boolean) = connection.setForeground(active)
    fun confirmDeliveryChecked() {
        val current = state.value
        if (!current.ready || current.resumeFailed) return
        connection.confirmDeliveryChecked()
        pluginSessions.confirmDeliveryChecked(current.threadId)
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
            val id = checkNotNull(state.value.threadId)
            val generation = pluginConnection
            pluginSessions.beginSend(id)
            try {
                connection.send(message, onSent)
            } finally {
                if (generation == pluginConnection) pluginSessions.endSend(id)
            }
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

    fun addPlugin() {
        val id = "plugin-" + java.util.UUID.randomUUID().toString()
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
        // Task checkpoints outlive a plugin definition. Removing/resetting the
        // definition must not silently erase persistent task progress.
        _plugins.value = _plugins.value.filterNot { it.id == id }
        pluginStore.save(_plugins.value)
    }

    fun resetPlugins() {
        pluginJobs.values.toList().forEach { it.cancel() }
        pluginJobs.clear()
        pluginRuns.clear()
        pluginStop.clear()
        _plugins.value = pluginStore.reset()
    }

    fun runPlugin(plugin: PluginDefinition) {
        startPlugin(plugin, null)
    }

    // Only a trusted task host binds this scope; scripts cannot choose another
    // plugin's identity or switch their data namespace during execution.
    fun runPluginForTask(plugin: PluginDefinition, taskId: String) {
        require(taskId.isNotBlank()) { "任务标识不能为空" }
        startPlugin(plugin, null, taskId = taskId)
    }

    fun stopPlugin(id: String) {
        pluginJobs.keys.filter { it.first == id }.toList().forEach { key ->
            pluginStop += key
            pluginJobs[key]?.cancel()
        }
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

    fun previewThread(thread: ThreadSummary, onLoaded: (Result<ConversationState>) -> Unit) {
        if (!state.value.ready) {
            onLoaded(Result.failure(IllegalStateException("会话尚未就绪")))
            return
        }
        submit {
            val result: Result<ConversationState> = try {
                val snapshot = chat.open(thread.id, preview = true)
                check(state.value.allThreads.any { it.id == thread.id }) { "会话已移除，请重新选择" }
                Result.success(CodexReducer.reduce(ConversationState(), snapshot))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Result.failure(e)
            }
            onLoaded(result)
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

    /** 只接受当前已解码协作项中的目标；路径、任意输入和旧连接不能触发跳转。 */
    fun openCollaborationThread(itemKey: String, targetId: String) {
        val parent = state.value.threadId ?: return
        val generation = pluginConnection
        fun allowed(): Boolean {
            val current = state.value
            val details = current.items[itemKey]?.collaboration ?: return false
            return current.threadId == parent && generation == pluginConnection &&
                details.navigationAllowed && details.targets.any { it.threadId == targetId } &&
                (details.senderThreadId == null || details.senderThreadId == parent)
        }
        if (!state.value.ready || !allowed() || targetId == parent) return
        submit {
            check(allowed()) { "协作目标已变化，请重新选择" }
            connection.resume(targetId)
            historyJob?.cancel()
        }
    }

    private fun commandThread(expectedThreadId: String?, generation: Long): String {
        val current = state.value
        check(generation == pluginConnection && current.threadId == expectedThreadId &&
            !expectedThreadId.isNullOrBlank() && !current.resumeFailed && !current.deliveryUncertain) {
            "连接或会话已变化，请重新执行命令"
        }
        return checkNotNull(expectedThreadId)
    }

    internal fun runGoal(
        operation: String,
        objective: String = "",
        expectedThreadId: String? = state.value.threadId,
        expectedConnection: Long = pluginConnection,
        onSuccess: (String) -> Unit,
    ) {
        if (!state.value.ready) return
        // 在设置 submitting 之前验证，避免过期的确认框占用新会话。
        if (expectedConnection != pluginConnection || expectedThreadId != state.value.threadId) return
        submit {
            val id = commandThread(expectedThreadId, expectedConnection)
            val message = when (operation) {
                "GET" -> goals.get(id)?.description() ?: "当前对话尚未设置目标。"
                "SET" -> goals.set(id, objective).description()
                "PAUSE" -> goals.pause(id).description()
                "RESUME" -> goals.resume(id).description()
                "CLEAR" -> if (goals.clear(id)) "目标已清除。" else "当前没有可清除的目标。"
                else -> error("未知目标操作")
            }
            commandThread(id, expectedConnection)
            onSuccess(message)
        }
    }

    internal fun compact(onSuccess: () -> Unit) {
        val current = state.value
        val generation = pluginConnection
        if (!current.ready || current.busy || current.pendingChoice) return
        submit {
            val id = commandThread(current.threadId, generation)
            chatCommands.compact(id)
            commandThread(id, generation)
            onSuccess()
        }
    }

    internal fun fork(onSuccess: () -> Unit) {
        val current = state.value
        val generation = pluginConnection
        if (!current.ready) return
        submit {
            val id = commandThread(current.threadId, generation)
            val fork = chatCommands.fork(id, current.model, current.effort)
            commandThread(id, generation)
            _state.update { it.copy(newThreads = listOf(fork) + it.newThreads.filterNot { row -> row.id == fork.id }) }
            try {
                connection.resume(fork.id, fork.cwd)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("分叉已创建（${fork.id}），但打开失败；请从会话列表核对，不要重复分叉。", failure)
            }
            historyJob?.cancel()
            onSuccess()
        }
    }

    private fun ThreadGoal.description(): String {
        val label = when (status) {
            "active" -> "进行中"
            "paused" -> "已暂停"
            "blocked" -> "受阻"
            "usageLimited", "budgetLimited" -> "达到用量限制"
            "complete" -> "已完成"
            else -> status
        }
        return "$objective\n\n状态：$label\n已用 Token：$tokensUsed" +
            (tokenBudget?.let { " / $it" } ?: "") + "\n已用时间：$timeUsedSeconds 秒"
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
        if (client.state.value != SocketState.READY ||
            state.value.connection != ConnectionStatus.CONNECTED || !pluginSessions.accept(event)) return
        val record = pluginEventHub.emit(
            connection = pluginConnection,
            event = event,
            threadId = event.threadId,
            turnId = event.turnId(),
            lastAgentText = if (pluginSessions.managed(event.threadId))
                pluginSessions.state(event.threadId, state.value).lastAgentText else null,
        )
        // Monitoring does not depend on the page; autonomous background execution is M4.
        if (connection.foreground && pluginSessions.managed(event.threadId) &&
            !state.value.deliveryUncertain && !state.value.resumeFailed) {
            firePlugins(event, record?.sequence ?: pluginEventHub.cursor())
        }
    }

    private fun invalidatePlugins() {
        // Preserve an ambiguous foreground send before revoking the per-connection registry.
        if (pluginSessions.sending(state.value.threadId)) {
            _state.update { it.copy(deliveryUncertain = true, awaitingTurn = false) }
        }
        pluginConnection++
        pluginEventHub.begin(pluginConnection)
        pluginSessions.clear()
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
        taskId: String? = null,
    ) {
        if (_plugins.value.count { it.id == plugin.id } != 1) {
            pluginLog("脚本标识缺失或重复，请保留代码并新建唯一插件后再运行。")
            return
        }
        try {
            PluginDataScope(plugin.id, taskId).also {
                val ids = listOfNotNull(it.pluginId, it.taskId)
                require(ids.all { id -> id.isNotEmpty() && id.length <= 256 &&
                    id.trim() == id && id.none(Char::isISOControl) }) { "插件或任务标识无效" }
            }
        } catch (error: IllegalArgumentException) {
            pluginLog("${plugin.name}：${error.message}")
            return
        }
        if (event == null && (!state.value.ready || state.value.deliveryUncertain || state.value.resumeFailed)) {
            pluginLog("请先连接并核对目标会话，再运行插件。")
            return
        }
        val target = event?.threadId ?: state.value.threadId
        val key = plugin.id to target
        if (pluginJobs[key]?.isActive == true) return
        pluginStop -= key
        val connectionId = pluginConnection
        val run = Any()
        val host = try {
            pluginHost(event, plugin.id, connectionId, cursor, target, key, run, taskId)
        } catch (e: IllegalStateException) {
            pluginLog("${plugin.name}：${e.message}")
            return
        }
        pluginRuns[key] = run
        val job = session.launch(start = CoroutineStart.LAZY) {
            try {
                val check = runtime.check(plugin.code)
                if (!check.ok) {
                    pluginLog("${plugin.name}：${check.error}")
                    return@launch
                }
                val result = withTimeout(300_000) {
                    runtime.run(plugin.code, host)
                }
                pluginLog("${plugin.name} → ${result ?: "null"}")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                pluginLog("${plugin.name} 失败：${e.message ?: "未知错误"}")
            } finally {
                if (pluginRuns[key] === run) {
                    pluginRuns.remove(key)
                    pluginJobs.remove(key)
                    pluginStop -= key
                }
            }
        }
        pluginJobs[key] = job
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
        target: String?,
        key: Pair<String, String?>,
        run: Any,
        taskId: String?,
    ): PluginHost =
        object : PluginHost {
            private val dataScope = PluginDataScope(pluginId, taskId)
            private fun dataSnapshot(snapshot: PluginDataSnapshot): Map<String, Any?> = mapOf(
                "revision" to snapshot.revision,
                "values" to PluginDataJson.toAny(JsonObject(snapshot.values)),
            )
            private val triggerEvent = event
            private var cursor = startCursor
            private val initial = state.value
            private var waitThreadId = target
            private var waitTurnId = event?.turnId() ?: targetState().turnId
            private var reply: PluginEventRecord? = null
            private fun targetState() = if (waitThreadId == null) initial else
                pluginSessions.state(waitThreadId, state.value)
            private fun checkConnection() {
                check(connection == pluginConnection && client.state.value == SocketState.READY) {
                    "连接已变更，请核对会话后重试"
                }
                check(pluginRuns[key] === run && key !in pluginStop) { "插件运行已停止" }
            }
            private fun checkAction() {
                checkConnection()
                check(this@CodexViewModel.connection.foreground && state.value.ready &&
                    !state.value.deliveryUncertain && !state.value.resumeFailed) {
                    "请回到前台并核对连接；后台自动执行尚未启用"
                }
            }
            override val context get() = targetState().toPluginContext(triggerEvent).let { ctx ->
                reply?.let { ctx.copy(lastAgentText = it.lastAgentText) } ?: ctx
            }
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

            override suspend fun send(text: String, options: Map<String, Any?>): Any? {
                checkAction()
                val id = options["threadId"]?.toString() ?: waitThreadId
                    ?: pluginNewThread(options).also { waitThreadId = it }
                val snapshot = pluginSessions.state(id, state.value)
                waitThreadId = id
                waitTurnId = null
                reply = null
                cursor = pluginEventHub.cursor() // Before RPC: completion may arrive before its reply.
                return pluginSend(text, options, snapshot).also {
                    checkConnection()
                    waitTurnId = it
                    pluginLog("$pluginId：发送消息（${text.length} 字）")
                }
            }

            override suspend fun wait(method: String, timeoutMs: Long): Any? {
                checkConnection()
                check(waitThreadId != null) { "请先绑定目标会话" }
                check(pluginSessions.managed(waitThreadId)) { "目标会话已移除，请重新核对会话" }
                val next = pluginEventHub.await(
                    connection = connection,
                    threadId = waitThreadId,
                    turnId = waitTurnId,
                    method = method,
                    afterSequence = cursor,
                    timeoutMs = timeoutMs.coerceIn(1, 300_000),
                )
                cursor = next.sequence
                if (method == "turn/completed") reply = next
                return mapOf(
                    "method" to next.event.method,
                    "params" to jsonToAny(next.event.params),
                )
            }

            override suspend fun newThread(options: Map<String, Any?>): Any? {
                checkAction()
                val snapshot = targetState()
                return pluginNewThread(options, snapshot).also {
                    checkConnection()
                    waitThreadId = it
                    waitTurnId = null
                    reply = null
                    cursor = pluginEventHub.cursor()
                    pluginLog("$pluginId：新建会话 $it")
                }
            }

            override suspend fun archive(threadId: String?): Any? {
                checkAction()
                val id = threadId ?: waitThreadId ?: return false
                check(!pluginSessions.inFlight(id)) { "请先结束目标会话并核对发送结果" }
                this@CodexViewModel.connection.removeThread(id, ThreadOperation.ARCHIVE)
                pluginLog("$pluginId：已归档 $id")
                return true
            }

            override suspend fun remove(threadId: String?): Any? {
                checkAction()
                val id = threadId ?: error("要删哪个会话？")
                check(!pluginSessions.inFlight(id)) { "请先结束目标会话并核对发送结果" }
                this@CodexViewModel.connection.removeThread(id, ThreadOperation.DELETE)
                pluginLog("$pluginId：已删除 $id")
                refreshThreads()
                return true
            }

            override suspend fun interrupt(threadId: String?): Any? {
                checkAction()
                val current = threadId?.let { pluginSessions.state(it, state.value) } ?: targetState()
                val targetId = current.threadId ?: return false
                val turnId = current.turnId ?: return false
                pluginLog("$pluginId：中断回合 $turnId")
                client.call(
                    "turn/interrupt",
                    buildJsonObject {
                        put("threadId", targetId)
                        put("turnId", turnId)
                    },
                )
                return true
            }

            override suspend fun list(options: Map<String, Any?>): Any? {
                checkConnection()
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
                checkConnection()
                val id = threadId ?: waitThreadId ?: return null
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
                checkConnection()
                val safe = pluginParams(method, params)
                pluginLog("$pluginId：调用 $method")
                return jsonToAny(client.call(method, safe))
            }

            override suspend fun get(key: String): Any? {
                checkConnection()
                return withContext(Dispatchers.IO) {
                    pluginDataStore.read(dataScope, key)?.let(PluginDataJson::toAny)
                }
            }

            override suspend fun set(key: String, value: Any?) {
                checkConnection()
                withContext(Dispatchers.IO) {
                    pluginDataStore.set(dataScope, key, PluginDataJson.fromAny(value))
                }
            }

            override suspend fun snapshot(): Map<String, Any?> {
                checkConnection()
                return withContext(Dispatchers.IO) { dataSnapshot(pluginDataStore.snapshot(dataScope)) }
            }

            override suspend fun transact(
                expectedRevision: Long,
                changes: Map<String, Any?>,
                removeKeys: List<String>,
            ): Map<String, Any?> {
                checkConnection()
                require(removeKeys.distinct().size == removeKeys.size) { "事务删键不能重复" }
                // Check the run on Main; IO touches only the bound store/data.
                // Cancellation may race with a successful atomic rename. A
                // caller must re-read revision instead of replaying the write.
                return withContext(Dispatchers.IO) {
                    dataSnapshot(pluginDataStore.transact(
                        dataScope, expectedRevision,
                        changes.mapValues { PluginDataJson.fromAny(it.value) }, removeKeys.toSet(),
                    ))
                }
            }

            override fun stop() {
                pluginStop += key
            }

            override fun isStopped(): Boolean = key in pluginStop || connection != pluginConnection ||
                pluginRuns[key] !== run
        }

    private suspend fun pluginSend(text: String, options: Map<String, Any?>, current: ConversationState): String {
        val requestedThread = options["threadId"]?.toString()
        val threadId = checkNotNull(current.threadId)
        check(!current.deliveryUncertain && !current.resumeFailed) { "请先核对目标会话" }
        val steer = requestedThread == null && current.turnId != null && current.busy
        check(steer || !current.pendingChoice || options["model"] != null) { "请先核对会话模型" }
        val model = options["model"]?.toString() ?: current.model
        val effort = options["effort"]?.toString() ?: current.effort.takeIf { model == current.model }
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
                model?.let { put("model", it) }
                effort?.let { put("effort", it) }
            }
        }
        val method = if (steer) "turn/steer" else "turn/start"
        pluginSessions.beginSend(threadId)
        val generation = pluginConnection
        try {
            val result = client.call(method, params) as? JsonObject
            check(generation == pluginConnection) { "连接已变更" }
            val turnId = result?.responseTurnId() ?: error("未收到回合 ID，请核对发送结果")
            check(!steer || turnId == current.turnId) { "回合不匹配，请核对发送结果" }
            val action = CodexAction.TurnSelected(turnId, threadId)
            pluginSessions.sent(action)
            reduce(action)
            return turnId
        } catch (e: Exception) {
            if (e !is RpcException && generation == pluginConnection) {
                pluginSessions.uncertain(threadId)
                _state.update {
                    if (it.threadId == threadId) it.copy(deliveryUncertain = true, awaitingTurn = false) else it
                }
            }
            throw e
        } finally {
            if (generation == pluginConnection) pluginSessions.endSend(threadId)
        }
    }

    private suspend fun pluginNewThread(
        options: Map<String, Any?>,
        current: ConversationState = state.value,
    ): String {
        check(state.value.ready) { "请等当前操作完成后再新建会话" }
        val model = options["model"]?.toString() ?: current.model
        val id = this.connection.start(state.value.copy(
            cwd = options["cwd"]?.toString() ?: current.cwd,
            model = model,
            effort = options["effort"]?.toString() ?: current.effort.takeIf { model == current.model },
        ), background = options["background"] == true || current.threadId != state.value.threadId)
        refreshThreads()
        return id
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
                buildJsonObject {
                    put("message", action.message)
                    state.value.threadId?.let { put("threadId", it) }
                },
            )
            notifyPlugins(event)
        }
    }

    private fun JsonObject.responseTurnId(): String? =
        string("turnId") ?: (this["turn"] as? JsonObject)?.string("id")

    private fun CodexEvent.turnId(): String? =
        params.string("turnId") ?: (params["turn"] as? JsonObject)?.string("id")
}
