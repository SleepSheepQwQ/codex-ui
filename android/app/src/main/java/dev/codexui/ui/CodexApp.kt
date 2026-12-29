package dev.codexui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.state.CodexViewModel
import dev.codexui.transport.AppServerEndpoint
import dev.codexui.ui.approval.RequestDialog
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.settings.Settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodexApp(viewModel: CodexViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val plugins by viewModel.plugins.collectAsStateWithLifecycle()
    val pluginLogs by viewModel.pluginLogs.collectAsStateWithLifecycle()
    var endpoint by remember(state.endpoint) { mutableStateOf(state.endpoint) }
    // Deliberately not saveable or persisted: the capability token only lives
    // for this connection and its automatic retries.
    var bearerToken by remember { mutableStateOf("") }
    var draft by rememberSaveable { mutableStateOf("") }
    var settings by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    val connected = state.connection == ConnectionStatus.CONNECTED
    BackHandler(settings || history) {
        settings = false
        history = false
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(if (settings) "设置" else if (history) "历史会话" else "Codex UI") },
                navigationIcon = { StatusDot(state.connection) },
                actions = {
                    if (settings || history) {
                        IconButton(onClick = { settings = false; history = false }) {
                            Icon(Icons.Default.Close, contentDescription = "返回对话")
                        }
                    } else {
                        IconButton(onClick = { history = true }, enabled = state.ready) {
                            Icon(Icons.Default.List, contentDescription = "历史会话")
                        }
                        IconButton(onClick = viewModel::newThread, enabled = state.ready) {
                            Icon(Icons.Default.Add, contentDescription = "新建会话")
                        }
                        IconButton(onClick = { settings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "设置")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (!settings && !history) Composer(
                draft = draft,
                busy = state.busy,
                enabled = state.canSend || (state.ready && state.busy && state.turnId != null &&
                    draft.isBlank() && !state.resumeFailed),
                onDraftChange = { draft = it },
                onSend = {
                    if (state.busy && draft.isBlank()) {
                        viewModel.interrupt()
                    } else {
                        val sent = draft
                        viewModel.send(sent) { if (draft == sent) draft = "" }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!connected || settings) {
                ConnectionBar(
                    endpoint = endpoint,
                    bearerToken = bearerToken,
                    state = state,
                    onEndpointChange = { endpoint = it },
                    onTokenChange = { bearerToken = it },
                    onConnect = {
                        viewModel.connect(endpoint, bearerToken)
                        bearerToken = ""
                        settings = false
                    },
                    onDisconnect = {
                        viewModel.disconnect()
                        history = false
                        bearerToken = ""
                    },
                )
            }
            val noticePadding = Modifier.padding(horizontal = 12.dp, vertical = 3.dp)
            if (state.creatingThread) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在新建对话…", modifier = noticePadding, style = MaterialTheme.typography.bodySmall)
            }
            state.connectionMessage?.let { message ->
                // Request failures can arrive while the socket is still connected.
                val tone = when (state.connection) {
                    ConnectionStatus.CONNECTING, ConnectionStatus.INITIALIZING,
                    ConnectionStatus.RECONNECTING, ConnectionStatus.RESTORING -> NoticeTone.INFO
                    else -> NoticeTone.ERROR
                }
                Notice(message, tone, noticePadding)
            }
            if (connected && state.resumeFailed) {
                Notice(
                    "原会话恢复失败，草稿仍保留。请手动选择会话或新建。",
                    NoticeTone.WARNING,
                    noticePadding,
                ) {
                    TextButton(
                        enabled = state.ready,
                        onClick = { settings = false; history = true; viewModel.refreshThreads() },
                    ) { Text("选择会话") }
                }
            }
            if (state.deliveryUncertain) {
                Notice(
                    "上次发送结果未知，未自动重发。请先核对会话记录，避免重复发送。",
                    NoticeTone.WARNING,
                    noticePadding,
                ) {
                    if (connected && !state.resumeFailed) {
                        TextButton(onClick = viewModel::confirmDeliveryChecked, enabled = state.ready) {
                            Text("已核对")
                        }
                    }
                }
            }
            if (connected && state.requests.isNotEmpty()) {
                RequestDialog(
                    requests = state.requests,
                    onDecision = viewModel::respond,
                    onAnswer = viewModel::answer,
                    currentThreadId = state.threadId,
                )
            }
            when {
                settings -> Settings(
                    state = state,
                    plugins = plugins,
                    pluginLogs = pluginLogs,
                    selectModel = viewModel::selectModel,
                    selectEffort = viewModel::selectEffort,
                    onAddPlugin = viewModel::addPlugin,
                    onResetPlugins = viewModel::resetPlugins,
                    onSavePlugin = viewModel::savePlugin,
                    onDeletePlugin = viewModel::deletePlugin,
                    onRunPlugin = viewModel::runPlugin,
                    onStopPlugin = viewModel::stopPlugin,
                )
                history && connected -> ThreadList(
                    state = state,
                    onRefresh = viewModel::refreshThreads,
                    onMore = viewModel::moreThreads,
                    onPreview = viewModel::previewThread,
                    onCheck = viewModel::checkThreads,
                    onProcessChecked = viewModel::processChecked,
                    onConfigure = viewModel::configureThread,
                    onSelect = { viewModel.resumeThread(it) { history = false } },
                )
                else -> {
                    UsageSummary(state)
                    Conversation(state, onOlder = viewModel::olderTurns)
                }
            }
        }
    }
}

@Composable
private fun ThreadList(
    state: ConversationState,
    onRefresh: () -> Unit,
    onMore: () -> Unit,
    onPreview: (ThreadSummary, (ConversationState) -> Unit) -> Unit,
    onCheck: (Set<String>) -> Unit,
    onProcessChecked: (ThreadOperation, Set<String>) -> Unit,
    onConfigure: (String?, ThreadChoice) -> Unit,
    onSelect: (ThreadSummary) -> Unit,
) {
    var preview by remember { mutableStateOf<ConversationState?>(null) }
    var configuring by remember { mutableStateOf<ThreadSummary?>(null) }
    var draftChoice by remember { mutableStateOf<ThreadChoice?>(null) }
    var actionsExpanded by remember { mutableStateOf(false) }
    var deleteTargets by remember { mutableStateOf<Set<String>?>(null) }

    val selectedCount = state.checkedThreads.size
    val actionsEnabled = state.ready && !state.loadingThreads && !state.batchRunning

    preview?.let { snapshot ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("只读预览 · 最近 3 个回合") },
            text = {
                if (snapshot.items.isEmpty()) Text("暂无消息")
                else Column(Modifier.heightIn(max = 420.dp)) { Conversation(snapshot) }
            },
            confirmButton = { TextButton(onClick = { preview = null }) { Text("关闭") } },
        )
    }
    configuring?.let { thread ->
        val choice = draftChoice
        AlertDialog(
            onDismissRequest = {
                configuring = null
                draftChoice = null
            },
            title = { Text("会话配置") },
            text = {
                if (choice == null) {
                    Text("暂无可用模型")
                } else {
                    ThreadConfigurationFields(
                        state = state,
                        choice = choice,
                        onChange = { draftChoice = it },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = choice != null && state.ready && state.allThreads.any { it.id == thread.id },
                    onClick = {
                        choice?.let { onConfigure(thread.id, it) }
                        configuring = null
                        draftChoice = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        configuring = null
                        draftChoice = null
                    },
                ) { Text("取消") }
            },
        )
    }
    deleteTargets?.let { targets ->
        val unchanged = targets == state.checkedThreads
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            title = { Text("永久删除会话？") },
            text = {
                Text(if (unchanged) "将删除已选的 ${targets.size} 个会话及其历史，且无法恢复。"
                    else "所选会话已变化，请取消后重新核对。")
            },
            confirmButton = {
                TextButton(
                    enabled = unchanged && targets.isNotEmpty() && actionsEnabled,
                    onClick = {
                        deleteTargets = null
                        onProcessChecked(ThreadOperation.DELETE, targets)
                    },
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteTargets = null }) { Text("取消") } },
        )
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (state.threadFailures.isNotEmpty()) {
            Notice(
                "${state.threadFailures.size} 个会话未处理成功，已保留勾选。请核对各行提示后重试。",
                NoticeTone.ERROR,
                Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
            )
        }
        if (!state.creatingThread && (state.loadingThreads || state.submitting || state.batchRunning)) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .testTag("threadList")
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item(key = "actions", contentType = "actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (selectedCount == 0) "历史会话" else "已选 $selectedCount 个会话",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    androidx.compose.foundation.layout.Box {
                        IconButton(
                            onClick = { actionsExpanded = true },
                            enabled = actionsEnabled,
                        ) {
                            Icon(Icons.Default.MoreVert, contentDescription = "会话操作")
                        }
                        DropdownMenu(
                            expanded = actionsExpanded,
                            onDismissRequest = { actionsExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("刷新") },
                                enabled = !state.loadingThreads && !state.batchRunning,
                                onClick = {
                                    actionsExpanded = false
                                    onRefresh()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("全选") },
                                enabled = state.allThreads.isNotEmpty() && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onCheck(state.allThreads.mapTo(mutableSetOf()) { it.id })
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("取消全选") },
                                enabled = selectedCount > 0 && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onCheck(emptySet())
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("归档所选") },
                                enabled = selectedCount > 0 && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onProcessChecked(ThreadOperation.ARCHIVE, state.checkedThreads)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("删除所选") },
                                enabled = selectedCount > 0 && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    deleteTargets = state.checkedThreads.toSet()
                                },
                            )
                        }
                    }
                }
            }
            val row: @Composable (ThreadSummary, Boolean) -> Unit = { thread, isNew ->
                val selected = thread.id == state.threadId
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        modifier = Modifier.testTag("threadCheck:${thread.id}"),
                        checked = thread.id in state.checkedThreads,
                        onCheckedChange = { checked ->
                            onCheck(
                                if (checked) state.checkedThreads + thread.id
                                else state.checkedThreads - thread.id,
                            )
                        },
                        enabled = actionsEnabled,
                    )
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surface,
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                        shape = RectangleShape,
                        onClick = { onSelect(thread) },
                        enabled = state.ready,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                            Text(
                                thread.name ?: thread.preview ?: if (isNew) "新对话 · ${thread.id.takeLast(8)}" else thread.id,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            thread.cwd?.let {
                                Text(
                                    it,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    androidx.compose.foundation.layout.Box {
                        var menuExpanded by remember(thread.id) { mutableStateOf(false) }
                        IconButton(
                            onClick = { menuExpanded = true },
                            enabled = actionsEnabled,
                        ) {
                            Icon(Icons.Default.MoreVert, contentDescription = "会话菜单")
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("配置") },
                                enabled = state.models.isNotEmpty(),
                                onClick = {
                                    menuExpanded = false
                                    configuring = thread
                                    draftChoice = state.threadChoices[thread.id]
                                        ?: ThreadChoice(
                                            state.model ?: state.models.firstOrNull()?.id.orEmpty(),
                                            state.effort ?: state.models.firstOrNull()?.defaultEffort,
                                        ).takeIf { it.model.isNotBlank() }
                                },
                            )
                        }
                    }
                    TextButton(
                        enabled = actionsEnabled,
                        onClick = { onPreview(thread) { preview = it } },
                    ) { Text("预览") }
                }
                state.threadFailures[thread.id]?.let { reason ->
                    Notice(reason, NoticeTone.ERROR, Modifier.testTag("threadFailure:${thread.id}"))
                }
            }
            item(key = "section:new", contentType = "section") {
                Text("新建对话 · ${state.newThreads.size}", style = MaterialTheme.typography.titleSmall)
            }
            items(state.newThreads, key = { "thread:${it.id}" }, contentType = { "thread" }) {
                row(it, true)
            }
            item(key = "section:ready", contentType = "section") {
                Text("已就绪 · ${state.threads.size}", style = MaterialTheme.typography.titleSmall)
            }
            items(state.threads, key = { "thread:${it.id}" }, contentType = { "thread" }) {
                row(it, false)
            }
            if (state.newThreads.isEmpty() && state.threads.isEmpty() && !state.loadingThreads && !state.creatingThread) {
                item(key = "empty", contentType = "empty") { Text("暂无历史会话") }
            }
            if (state.threadsCursor != null) {
                item(key = "more", contentType = "more") {
                    TextButton(
                        enabled = !state.loadingThreads && !state.batchRunning,
                        onClick = onMore,
                    ) { Text("加载更多会话") }
                }
            }
        }
    }
}

@Composable
private fun ThreadConfigurationFields(
    state: ConversationState,
    choice: ThreadChoice,
    onChange: (ThreadChoice) -> Unit,
) {
    val model = state.models.firstOrNull { it.id == choice.model }
    val modelOptions = state.models.associate { it.id to it.displayName }
    val efforts = buildMap {
        put("__default__", "服务端默认")
        model?.supportedEfforts?.forEach { put(it, it) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ThreadPicker(
            label = "模型",
            value = choice.model,
            options = modelOptions,
            onSelect = { id ->
                val selected = state.models.firstOrNull { it.id == id }
                onChange(ThreadChoice(id, selected?.defaultEffort))
            },
        )
        ThreadPicker(
            label = "思考档位",
            value = choice.effort ?: "__default__",
            options = efforts,
            onSelect = { id ->
                onChange(choice.copy(effort = id.takeUnless { it == "__default__" }))
            },
        )
    }
}

@Composable
private fun ThreadPicker(
    label: String,
    value: String?,
    options: Map<String, String>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = options.isNotEmpty(),
            shape = RectangleShape,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("$label：${value?.let { options[it] ?: it } ?: "服务端默认"}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(if (id == name) id else "$name · $id") },
                    onClick = {
                        onSelect(id)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectionBar(
    endpoint: String,
    bearerToken: String,
    state: ConversationState,
    onEndpointChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp),
    ) {
        val status = when (state.connection) {
            ConnectionStatus.CONNECTING -> "连接中"
            ConnectionStatus.INITIALIZING -> "初始化中"
            ConnectionStatus.RECONNECTING -> "等待重连"
            ConnectionStatus.RESTORING -> "恢复会话中"
            ConnectionStatus.CONNECTED -> "就绪"
            else -> null
        }
        if (status != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$status · ${state.endpoint}", modifier = Modifier.weight(1f))
                OutlinedButton(onClick = onDisconnect, shape = RectangleShape) {
                    Text(if (state.connection == ConnectionStatus.CONNECTED) "断开连接" else "取消")
                }
            }
            return@Column
        }
        val migration = AppServerEndpoint.migration(endpoint)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = endpoint,
                onValueChange = onEndpointChange,
                modifier = Modifier.weight(1f).testTag("endpoint"),
                singleLine = true,
                shape = RectangleShape,
                label = { Text("app-server 地址") },
                placeholder = { Text("ws://127.0.0.1:8787") },
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onConnect,
                enabled = migration == null,
                shape = RectangleShape,
            ) {
                Text("连接")
            }
        }
        OutlinedTextField(
            value = bearerToken,
            onValueChange = onTokenChange,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            singleLine = true,
            shape = RectangleShape,
            label = { Text("WebSocket capability token（可选）") },
            placeholder = { Text("仅本次连接和重连使用，不保存") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
        )
        migration?.let { suggestion ->
            Notice(
                "检测到旧版地址。请确认后迁移为：$suggestion",
                NoticeTone.WARNING,
                modifier = Modifier.padding(top = 6.dp),
            )
            OutlinedButton(
                onClick = { onEndpointChange(suggestion) },
                shape = RectangleShape,
                modifier = Modifier.padding(top = 4.dp),
            ) { Text("迁移地址") }
        }
        Text(
            "仅支持本机回环地址。令牌仅用于本次握手，不保存。",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun StatusDot(status: ConnectionStatus) {
    val color = when (status) {
        ConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.secondary
        ConnectionStatus.CONNECTING, ConnectionStatus.INITIALIZING,
        ConnectionStatus.RECONNECTING, ConnectionStatus.RESTORING -> MaterialTheme.colorScheme.tertiary
        ConnectionStatus.ERROR -> MaterialTheme.colorScheme.error
        ConnectionStatus.DISCONNECTED -> MaterialTheme.colorScheme.outline
    }
    Surface(
        color = color,
        shape = RectangleShape,
        modifier = Modifier
            .padding(start = 16.dp)
            .width(10.dp)
            .height(10.dp),
    ) {}
}

@Composable
private fun UsageSummary(state: ConversationState) {
    if (state.threadId == null) return
    val usage = state.usage
    val percent = usage?.usedPercent
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            text = buildString {
                append(if (state.knownTurnCount == null) "已加载 ${state.turnCount} 回合" else "回合 ${state.turnCount}")
                when {
                    state.busy -> append(" · 进行中")
                    state.lastTurnStatus == "interrupted" -> append(" · 已中断")
                    state.lastTurnStatus == "failed" -> append(" · 失败")
                    state.lastTurnStatus == "completed" -> append(" · 已完成")
                }
                usage?.lastInputTokens?.let { append(" · 输入 $it") }
                usage?.outputTokens?.let { append(" · 输出 $it") }
                usage?.freeTokens?.let { append(" · 剩余 $it") }
            },
            style = MaterialTheme.typography.labelSmall,
        )
        if (percent != null) {
            LinearProgressIndicator(
                progress = { (percent / 100.0).coerceIn(0.0, 1.0).toFloat() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun Composer(
    draft: String,
    busy: Boolean,
    enabled: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.imePadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier.weight(1f).testTag("composer"),
                minLines = 1,
                maxLines = 4,
                shape = RectangleShape,
                placeholder = { Text(if (busy) "可插话；留空则中断" else "输入消息") },
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = onSend, enabled = enabled && (busy || draft.isNotBlank())) {
                Icon(
                    if (busy && draft.isBlank()) Icons.Default.Stop else Icons.Default.Send,
                    contentDescription = if (!busy) "发送" else if (draft.isBlank()) "中断" else "插话",
                )
            }
        }
    }
}
