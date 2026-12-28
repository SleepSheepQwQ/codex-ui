package dev.codexui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadSummary
import dev.codexui.state.CodexViewModel
import dev.codexui.transport.AppServerEndpoint
import dev.codexui.ui.approval.RequestDialog
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.settings.Settings

@Composable
fun CodexUiTheme(content: @Composable () -> Unit) {
    val square = RoundedCornerShape(0.dp)
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Color(0xFF1B1B1B),
            onPrimary = Color.White,
            secondary = Color(0xFF404040),
            onSecondary = Color.White,
            background = Color(0xFFF7F7F7),
            onBackground = Color(0xFF1B1B1B),
            surface = Color(0xFFF7F7F7),
            onSurface = Color(0xFF1B1B1B),
            surfaceVariant = Color(0xFFE4E4E4),
            onSurfaceVariant = Color(0xFF404040),
            outline = Color(0xFF6B6B6B),
        ),
        shapes = Shapes(
            extraSmall = square,
            small = square,
            medium = square,
            large = square,
            extraLarge = square,
        ),
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodexApp(viewModel: CodexViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val plugins by viewModel.plugins.collectAsStateWithLifecycle()
    val pluginLogs by viewModel.pluginLogs.collectAsStateWithLifecycle()
    var endpoint by remember(state.endpoint) { mutableStateOf(state.endpoint) }
    // Deliberately not saveable or persisted: the capability token only lives
    // for this in-memory connection attempt.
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
                enabled = state.ready && (!state.busy || state.turnId != null),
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
            state.connectionMessage?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
            }
            if (connected) state.requests.firstOrNull()?.let { request ->
                RequestDialog(
                    request = request,
                    count = state.requests.size,
                    onDecision = { viewModel.respond(request, it) },
                    onAnswer = { viewModel.answer(request, it) },
                    onUnsupported = { viewModel.rejectUnsupported(request) },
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
                    threads = state.threads,
                    selectedId = state.threadId,
                    onRefresh = viewModel::refreshThreads,
                    onSelect = { viewModel.resumeThread(it); history = false },
                )
                else -> {
                    UsageSummary(state)
                    Conversation(state)
                }
            }
        }
    }
}

@Composable
private fun ThreadList(
    threads: List<ThreadSummary>,
    selectedId: String?,
    onRefresh: () -> Unit,
    onSelect: (ThreadSummary) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (threads.isEmpty()) item { Text("暂无历史会话") }
            itemsIndexed(
                items = threads,
                key = { _, thread -> thread.id },
            ) { _, thread ->
                val selected = thread.id == selectedId
                Surface(
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    shape = RectangleShape,
                    onClick = { onSelect(thread) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                        Text(
                            thread.name ?: thread.preview ?: thread.id,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        thread.cwd?.let {
                            Text(
                                it,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(
            onClick = onRefresh,
            shape = RectangleShape,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
        ) {
            Icon(Icons.Default.Refresh, contentDescription = "刷新会话")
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
                modifier = Modifier.weight(1f),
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
            placeholder = { Text("仅本次连接使用，不保存") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
        )
        migration?.let { suggestion ->
            Text(
                "检测到旧版地址。请确认后迁移为：$suggestion",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 6.dp),
                style = MaterialTheme.typography.bodySmall,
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
        ConnectionStatus.CONNECTED -> Color(0xFF2E7D32)
        ConnectionStatus.CONNECTING, ConnectionStatus.INITIALIZING -> Color(0xFFF9A825)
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
    val usage = state.usage ?: return
    val percent = usage.usedPercent
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            text = buildString {
                append("回合 ${state.turnCount}")
                usage.lastInputTokens?.let { append(" · 输入 $it") }
                usage.outputTokens?.let { append(" · 输出 $it") }
                usage.freeTokens?.let { append(" · 剩余 $it") }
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
                modifier = Modifier.weight(1f),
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
