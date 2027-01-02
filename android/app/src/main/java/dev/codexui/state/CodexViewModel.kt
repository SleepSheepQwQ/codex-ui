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
import dev.codexui.tasks.LocalTask
import dev.codexui.tasks.LocalTaskStore
import dev.codexui.tasks.TaskBoardController
import dev.codexui.tasks.TaskRules
import dev.codexui.tasks.taskHostModule
import dev.codexui.host.HostRuntime
import dev.codexui.host.HostIdentity
import dev.codexui.host.HostCaller
import dev.codexui.host.McpHostAdapter
import dev.codexui.host.EmbeddedMcpServer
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        isThreadInFlight = { pluginSessions.inFlight(it) || taskOwnsThread(it) },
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
    val host = HostRuntime()
    private val mcpAdapter = McpHostAdapter(host)
    private val mcpServer = EmbeddedMcpServer(mcpAdapter, viewModelScope)
    private val _mcpAccess = MutableStateFlow<TaskMcpAccess?>(null)
    val mcpAccess = _mcpAccess.asStateFlow()
    private var mcpGeneration = 0L
    private val mcpLock = Mutex()
    // 标记只在任务首次启用时持久化；普通聊天/逐 token 路径不读取任务文件。
    private var taskRecoveryRequired = preferences.getBoolean("native_task_board_enabled_v1", false)

    private val tasksDelegate = lazy {
        TaskBoardController(
            LocalTaskStore(PluginDataStores.forFile(java.io.File(getApplication<Application>().filesDir, "task-board.v1.json"))),
            TaskSessionBackend(
                current = { state.value }, foreground = { connection.foreground }, epoch = { pluginConnection },
                start = { task ->
                    connection.start(state.value.copy(cwd = task.cwd, model = task.model, effort = task.effort), background = true)
                },
                sendTurn = { task, prompt ->
                    val target = pluginSessions.state(task.threadId, state.value)
                    check(!target.busy && !target.deliveryUncertain) { "任务会话已有活动或未知回合" }
                    check((task.model == null || target.model == task.model) &&
                        (task.effort == null || target.effort == task.effort) &&
                        (task.cwd == null || target.cwd == task.cwd)) { "任务会话配置已改变，请核对后重规划" }
                    pluginSend(prompt, mapOf("threadId" to task.threadId), target, taskDispatch = true)
                },
                rpc = client::call, events = pluginEventHub,
            ),
            viewModelScope,
            beforeLoad = {
                taskRecoveryRequired = true
                // 必须先落盘，再允许任务创建任何外部执行者；apply() 不提供这个顺序保证。
                withContext(Dispatchers.IO) {
                    check(preferences.edit().putBoolean("native_task_board_enabled_v1", true).commit()) { "任务恢复标记未能保存，禁止启用任务" }
                }
            },
        ).also { host.install(taskHostModule(it)) }
    }
    val tasks: TaskBoardController get() = tasksDelegate.value

    init {
        // 仅曾启用任务的安装恢复任务文件；完成前禁止聊天/插件绕过旧任务写权。
        if (taskRecoveryRequired) viewModelScope.launch { tasks.load() }
    }

    fun exposeTaskMcp(task: LocalTask) {
        val generation = ++mcpGeneration
        viewModelScope.launch {
            mcpLock.withLock {
                if (generation != mcpGeneration) return@withLock
                var pendingPermit: dev.codexui.host.HostPermit? = null
                try {
                    val current = checkNotNull(tasks.state.value.snapshot?.tasks?.firstOrNull { it.id == task.id }) { "请先读取任务" }
                    check(current == task) { "任务已变化，请重新读取后授权" }
                    _mcpAccess.value?.let { mcpAdapter.revoke(it.token) }
                    _mcpAccess.value = null
                    val permit = host.grant(HostIdentity("mcp-${task.id}", HostCaller.MODEL,
                        mapOf("taskId" to task.id, "attempt" to task.attempt.toString())),
                        setOf("tasks" to "read", "tasks" to "propose") +
                            if (task.phase == dev.codexui.tasks.TaskPhase.RUNNING) setOf("tasks" to "report") else emptySet())
                    pendingPermit = permit
                    val endpoint = withContext(Dispatchers.IO) { mcpServer.start() }
                    check(generation == mcpGeneration) { "MCP 启用请求已撤回" }
                    check(tasks.state.value.snapshot?.tasks?.firstOrNull { it.id == task.id } == current) { "启动服务期间任务已变化，请重新授权" }
                    _mcpAccess.value = TaskMcpAccess(endpoint, mcpAdapter.expose(permit), task.id)
                    pendingPermit = null
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (generation == mcpGeneration) reduce(CodexAction.Error("无法提供 MCP 能力：${error.message}"))
                } finally {
                    pendingPermit?.let(host::revoke)
                    // stop 可能先于 IO 上的 start 返回；迟到的启用不能留下空监听器。
                    if (_mcpAccess.value == null) mcpServer.close()
                }
            }
        }
    }

    fun stopTaskMcp() {
        mcpGeneration++
        mcpServer.close()
        _mcpAccess.value = null
    }

    private fun taskOwnsThread(id: String?): Boolean {
        if (!tasksDelegate.isInitialized()) return taskRecoveryRequired
        val board = tasks.state.value
        if (board.blocked || taskRecoveryRequired && !board.ready) return true
        return id != null && board.snapshot?.tasks.orEmpty().any {
            it.endpoint == state.value.endpoint && it.threadId == id &&
                (it.phase in TaskRules.active || it.phase == dev.codexui.tasks.TaskPhase.CHECK)
        }
    }

    fun openTaskThread(task: LocalTask, onLoaded: () -> Unit) {
        if (task.endpoint != state.value.endpoint || task.threadId == null) return
        submit {
            connection.resume(task.threadId, task.cwd)
            historyJob?.cancel()
            onLoaded()
        }
    }

    fun connect(endpoint: String = state.value.endpoint, bearerToken: String? = null) =
        connection.connect(endpoint, bearerToken)

    fun disconnect() = connection.disconnect()
    fun setForeground(active: Boolean) {
        if (!active && tasksDelegate.isInitialized()) tasks.revoke("App 已进入后台：撤销后续派发，继续观察已发送回合；回前台不会自动恢复授权")
        connection.setForeground(active)
    }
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
        if (taskOwnsThread(state.value.threadId)) {
            reduce(CodexAction.Error("此会话属于活动或待核对任务，请在任务栏中暂停或核对，避免并发写入"))
            return
        }
        submit {
            if (state.value.threadId == null) startThread()
            val id = checkNotNull(state.value.threadId)
            check(!taskOwnsThread(id)) { "任务恢复尚未完成或会话写权已改变，请先核对任务" }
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
        mcpServer.close()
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
        if (tasksDelegate.isInitialized()) tasks.revoke("连接已失效：撤销后续派发；旧任务结果不明时必须核对，不自动重发")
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

    private suspend fun pluginSend(text: String, options: Map<String, Any?>, current: ConversationState, taskDispatch: Boolean = false): String {
        val requestedThread = options["threadId"]?.toString()
        val threadId = checkNotNull(current.threadId)
        check(taskDispatch || !taskOwnsThread(threadId)) { "任务正在占用此会话，插件不能绕过任务写入权" }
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
        check(!taskOwnsThread(null)) { "任务恢复或存储核对尚未完成，暂不创建插件会话" }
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

data class TaskMcpAccess(val endpoint: String, val token: String, val taskId: String)
