package dev.codexui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.state.CodexViewModel
import dev.codexui.transport.AppServerEndpoint
import dev.codexui.ui.approval.RequestDialog
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.rememberConversationReadingState
import dev.codexui.ui.settings.AppDisplay
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Settings
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.touchHeight
import dev.codexui.ui.settings.touchTarget
import dev.codexui.ui.settings.PluginPage
import kotlinx.coroutines.launch

@Composable
fun CodexApp(viewModel: CodexViewModel = viewModel()) {
    AppDisplay { openDisplay -> AppContent(viewModel, openDisplay) }
}

private enum class AppDestination {
    CHAT,
    HISTORY,
    CONNECTION,
    SETTINGS,
    PLUGINS,
}

private data class DrawerEntry(
    val label: String,
    val icon: ImageVector,
    val destination: AppDestination,
    val element: Element,
)

@Composable
private fun AppIcon(
    element: Element,
    icon: ImageVector,
    description: String,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit,
) = Sized(element) {
    // Make the reserved space clickable even when the icon itself is scaled down.
    val target = touchTarget()
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = if (compact) Modifier.width(target).heightIn(min = target)
            else Modifier.sizeIn(minWidth = target, minHeight = target),
    ) { Icon(icon, contentDescription = description) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppContent(viewModel: CodexViewModel, openDisplay: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val plugins by viewModel.plugins.collectAsStateWithLifecycle()
    val pluginLogs by viewModel.pluginLogs.collectAsStateWithLifecycle()
    var endpoint by remember(state.endpoint) { mutableStateOf(state.endpoint) }
    // Deliberately not saveable or persisted: the capability token only lives
    // for this connection and its automatic retries.
    var bearerToken by remember { mutableStateOf("") }
    var draft by rememberSaveable { mutableStateOf("") }
    var destination by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    // Keep the active chat's position and open details while another page is shown.
    // Read-only previews own a separate state, even for the same thread.
    val chatReading = rememberConversationReadingState(state)
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val connected = state.connection == ConnectionStatus.CONNECTED
    val canDemo = (state.connection == ConnectionStatus.DISCONNECTED || state.connection == ConnectionStatus.ERROR) &&
        state.threadId == null && !state.deliveryUncertain
    var showDemo by rememberSaveable(canDemo) { mutableStateOf(false) }
    if (canDemo && showDemo) {
        OfflineDemo(openDisplay, exit = { showDemo = false })
        return
    }
    fun goBack() {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else if (destination == AppDestination.HISTORY &&
            state.checkedThreads.isNotEmpty() && !state.batchRunning) {
            viewModel.checkThreads(emptySet())
        } else {
            destination = AppDestination.CHAT
        }
    }
    BackHandler(drawerState.isOpen || destination != AppDestination.CHAT, onBack = ::goBack)

    val drawerEntries = remember {
        listOf(
            DrawerEntry("新建对话", Icons.Default.Add, AppDestination.CHAT, Element.NEW),
            DrawerEntry("对话列表", Icons.Default.List, AppDestination.HISTORY, Element.HISTORY),
            DrawerEntry("连接管理", Icons.Default.Link, AppDestination.CONNECTION, Element.CONNECTION_BUTTON),
            DrawerEntry("设置", Icons.Default.Settings, AppDestination.SETTINGS, Element.SETTINGS_BUTTON),
            DrawerEntry("插件", Icons.Default.Extension, AppDestination.PLUGINS, Element.PLUGINS_BUTTON),
        )
    }
    val title = when (destination) {
        AppDestination.HISTORY -> "历史会话"
        AppDestination.CONNECTION -> "连接管理"
        AppDestination.SETTINGS -> "设置"
        AppDestination.PLUGINS -> "插件"
        AppDestination.CHAT -> state.threadId?.let { id ->
            remember(id, state.newThreads, state.threads) {
                state.allThreads.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
                    ?: "会话 · ${id.takeLast(8)}"
            }
        } ?: "Codex UI"
    }
    val connectionBar: @Composable () -> Unit = {
        ConnectionBar(
            endpoint = endpoint,
            bearerToken = bearerToken,
            state = state,
            onEndpointChange = { endpoint = it },
            onTokenChange = { bearerToken = it },
            onConnect = {
                viewModel.connect(endpoint, bearerToken)
                bearerToken = ""
            },
            onDisconnect = {
                viewModel.disconnect()
                bearerToken = ""
            },
        )
    }
    fun handleDrawerClick(entry: DrawerEntry) {
        destination = entry.destination
        scope.launch { drawerState.close() }
        if (entry.destination == AppDestination.CHAT && state.ready && !state.pendingChoice) {
            viewModel.newThread()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerShape = RectangleShape,
                drawerContainerColor = MaterialTheme.colorScheme.surface,
                // Reserve a dismissible scrim even below the standard 360 dp sheet width.
                modifier = Modifier
                    .widthIn(max = 400.dp)
                    .fillMaxWidth(0.9f)
                    .testTag("drawer"),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 16.dp)
                        .testTag("drawerList"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text("Codex UI", style = MaterialTheme.typography.titleLarge)
                            Text(
                                if (connected) state.connection.label
                                else "${state.connection.label} · 连接后可新建和查看对话",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    items(drawerEntries, key = { it.destination.name }) { entry ->
                        val enabled = when (entry.destination) {
                            AppDestination.CHAT -> state.ready && !state.pendingChoice
                            AppDestination.HISTORY -> connected && !state.batchRunning
                            else -> true
                        }
                        Sized(entry.element) {
                            NavigationDrawerItem(
                                label = { Text(entry.label) },
                                icon = { Icon(entry.icon, contentDescription = null) },
                                // New conversation is an action, not the currently open chat.
                                selected = destination == entry.destination && destination != AppDestination.CHAT,
                                shape = RectangleShape,
                                onClick = { if (enabled) handleDrawerClick(entry) },
                                modifier = Modifier
                                    .testTag("drawer:${entry.label}")
                                    .touchHeight()
                                    .alpha(if (enabled) 1f else 0.38f)
                                    .then(if (enabled) Modifier else Modifier.semantics { disabled() }),
                            )
                        }
                    }
                }
            }
        },
    ) {
        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Sized(Element.TITLE) {
                            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    navigationIcon = {
                        AppIcon(Element.DRAWER, Icons.Default.Menu, "打开菜单") {
                            scope.launch { drawerState.open() }
                        }
                    },
                    actions = {
                        Sized(Element.STATUS) { StatusDot(state.connection) }
                        if (destination != AppDestination.CHAT) {
                            val selecting = destination == AppDestination.HISTORY &&
                                state.checkedThreads.isNotEmpty() && !state.batchRunning
                            AppIcon(
                                Element.BACK,
                                Icons.Default.Close,
                                if (selecting) "退出多选" else "返回对话",
                                onClick = ::goBack,
                            )
                        }
                    },
                )
            },
            bottomBar = {
                if (destination == AppDestination.CHAT) Composer(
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
                if (!connected && destination == AppDestination.CHAT) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        connectionBar()
                        if (canDemo) {
                            OutlinedButton(
                                onClick = { showDemo = true },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                            ) { Text("离线体验") }
                        }
                    }
                }
                val noticePadding = Modifier.padding(horizontal = 12.dp, vertical = 3.dp)
                if (connected && state.pendingChoice) {
                    if (state.loadingModels) Notice("正在恢复会话模型…", NoticeTone.INFO, noticePadding)
                    else Notice("尚未核对保存的模型，请重新加载。", NoticeTone.WARNING, noticePadding) {
                        TextButton(onClick = viewModel::refreshModels) { Text("重试") }
                    }
                }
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
                            onClick = { destination = AppDestination.HISTORY; viewModel.refreshThreads() },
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
                when (destination) {
                    AppDestination.CONNECTION -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        connectionBar()
                    }
                    AppDestination.SETTINGS -> Settings(
                        openDisplay = openDisplay,
                        state = state,
                        selectModel = viewModel::selectModel,
                        selectEffort = viewModel::selectEffort,
                    )
                    AppDestination.PLUGINS -> PluginPage(
                        plugins = plugins,
                        pluginLogs = pluginLogs,
                        onAddPlugin = viewModel::addPlugin,
                        onResetPlugins = viewModel::resetPlugins,
                        onSavePlugin = viewModel::savePlugin,
                        onDeletePlugin = viewModel::deletePlugin,
                        onRunPlugin = viewModel::runPlugin,
                        onStopPlugin = viewModel::stopPlugin,
                    )
                    AppDestination.HISTORY -> if (connected) ThreadList(
                        state = HistoryState.from(state),
                        onRefresh = viewModel::refreshThreads,
                        onMore = viewModel::moreThreads,
                        onPreview = viewModel::previewThread,
                        onCheck = viewModel::checkThreads,
                        onProcessChecked = viewModel::processChecked,
                        onConfigure = viewModel::configureThread,
                        onSelect = remember(viewModel) {
                            { thread: ThreadSummary ->
                                viewModel.resumeThread(thread) { destination = AppDestination.CHAT }
                            }
                        },
                    ) else Notice("连接 app-server 后才能查看历史会话。", NoticeTone.INFO, noticePadding)
                    AppDestination.CHAT -> {
                        Sized(Element.USAGE) { UsageSummary(state) }
                        Conversation(state, onOlder = viewModel::olderTurns, reading = chatReading)
                    }
                }
            }
        }
    }
}

// The chat changes on every delta. Project only the immutable snapshots used
// by history so Compose can skip the entire list during streaming.
@Immutable
internal data class HistoryState(
    val newThreads: List<ThreadSummary>,
    val threads: List<ThreadSummary>,
    val threadsCursor: String?,
    val threadId: String?,
    val checkedThreads: Set<String>,
    val threadFailures: Map<String, String>,
    val threadChoices: Map<String, ThreadChoice>,
    val models: List<ModelOption>,
    val model: String?,
    val effort: String?,
    val ready: Boolean,
    val creatingThread: Boolean,
    val loadingThreads: Boolean,
    val submitting: Boolean,
    val batchRunning: Boolean,
) {
    companion object {
        fun from(state: ConversationState) = with(state) {
            HistoryState(newThreads, threads, threadsCursor, threadId, checkedThreads, threadFailures,
                threadChoices, models, model, effort, ready, creatingThread, loadingThreads, submitting, batchRunning)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ThreadList(
    state: HistoryState,
    onRefresh: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    onPreview: (ThreadSummary, (ConversationState) -> Unit) -> Unit,
    onCheck: (Set<String>) -> Unit,
    onProcessChecked: ((ThreadOperation, Set<String>) -> Unit)? = null,
    onConfigure: ((String?, ThreadChoice) -> Unit)? = null,
    onSelect: ((ThreadSummary) -> Unit)? = null,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Decide once for both sections, including the space needed *after* a
    // long press. Toggling selection must not move the trailing actions.
    val em = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.fontSize.toDp() }
    // Three targets, list/title insets and button padding, plus space for
    // roughly six title characters and the two-character preview label.
    val compact = maxWidth < maxOf(touchTarget(), 48.dp) * 3 + 64.dp + em * 8
    var preview by remember { mutableStateOf<ConversationState?>(null) }
    var configuring by remember { mutableStateOf<ThreadSummary?>(null) }
    var draftChoice by remember { mutableStateOf<ThreadChoice?>(null) }
    var actionsExpanded by remember { mutableStateOf(false) }
    var deleteTargets by remember { mutableStateOf<Set<String>?>(null) }

    val selectedCount = state.checkedThreads.size
    val actionsEnabled = state.ready && !state.loadingThreads && !state.batchRunning

    Sized(Element.DIALOG) {
        preview?.let { snapshot ->
            AlertDialog(
                onDismissRequest = { preview = null },
                title = { Text("只读预览 · 最近 3 个回合") },
                text = {
                    if (snapshot.items.isEmpty()) Text("暂无消息")
                    else Sized(null) { Column(Modifier.heightIn(max = 420.dp)) { Conversation(snapshot) } }
                },
                confirmButton = { TextButton(onClick = { preview = null }) { Text("关闭") } },
            )
        }
        if (onConfigure != null) configuring?.let { thread ->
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
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            ThreadConfigurationFields(
                                state = state,
                                choice = choice,
                                onChange = { draftChoice = it },
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = choice != null && state.ready &&
                            (state.newThreads.any { it.id == thread.id } || state.threads.any { it.id == thread.id }),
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
        if (onProcessChecked != null) deleteTargets?.let { targets ->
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
                    Box {
                        AppIcon(Element.ACTIONS, Icons.Default.MoreVert, "会话操作", actionsEnabled) { actionsExpanded = true }
                        ScaledMenu(
                            expanded = actionsExpanded,
                            onDismissRequest = { actionsExpanded = false },
                        ) {
                            if (onRefresh != null) DropdownMenuItem(
                                text = { Text("刷新") },
                                enabled = !state.loadingThreads && !state.batchRunning,
                                onClick = {
                                    actionsExpanded = false
                                    onRefresh()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("全选") },
                                enabled = (state.newThreads.isNotEmpty() || state.threads.isNotEmpty()) && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onCheck((state.newThreads + state.threads).mapTo(mutableSetOf()) { it.id })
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
                            if (onProcessChecked != null) DropdownMenuItem(
                                text = { Text("归档所选") },
                                enabled = selectedCount > 0 && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onProcessChecked(ThreadOperation.ARCHIVE, state.checkedThreads)
                                },
                            )
                            if (onProcessChecked != null) DropdownMenuItem(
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
                val checked = thread.id in state.checkedThreads
                val showPreview = { onPreview(thread) { preview = it } }
                val toggle = {
                    onCheck(if (checked) state.checkedThreads - thread.id else state.checkedThreads + thread.id)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (selectedCount > 0) Sized(Element.CHECK) {
                        // Give the entire cell one toggle action, including
                        // the space around the scaled checkbox glyph.
                        val target = touchTarget()
                        Box(
                            modifier = Modifier.testTag("threadCheck:${thread.id}")
                                .size(if (compact) target else maxOf(target, 48.dp))
                                .toggleable(checked, enabled = actionsEnabled, role = Role.Checkbox) { toggle() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = actionsEnabled)
                        }
                    }
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surface,
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                        shape = RectangleShape,
                        modifier = Modifier.weight(1f).testTag("threadTitle:${thread.id}")
                            .combinedClickable(
                                enabled = if (selectedCount > 0) actionsEnabled else state.ready,
                                role = Role.Button,
                                onLongClickLabel = "多选会话",
                                onLongClick = if (actionsEnabled) toggle else null,
                                onClick = {
                                    when {
                                        selectedCount > 0 -> toggle()
                                        onSelect != null -> onSelect(thread)
                                        else -> showPreview()
                                    }
                                },
                            ).touchHeight(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = if (compact) 4.dp else 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Sized(Element.THREAD) {
                                Text(
                                    thread.name ?: thread.preview ?: if (isNew) "新对话 · ${thread.id.takeLast(8)}" else thread.id,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            thread.cwd?.let {
                                Sized(Element.DIRECTORY) {
                                    Text(
                                        it,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                    if (onConfigure != null) Box {
                        var menuExpanded by remember(thread.id) { mutableStateOf(false) }
                        AppIcon(Element.MENU, Icons.Default.MoreVert, "会话菜单", actionsEnabled, compact) { menuExpanded = true }
                        if (menuExpanded) ScaledMenu(
                            expanded = true,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("配置") },
                                enabled = state.models.isNotEmpty(),
                                onClick = {
                                    menuExpanded = false
                                    configuring = thread
                                    draftChoice = state.threadChoices[thread.id]?.availableIn(state.models)
                                        ?: state.model?.let { ThreadChoice(it, state.effort).availableIn(state.models) }
                                        ?: state.models.firstOrNull()?.let { ThreadChoice(it.id, it.defaultEffort) }
                                },
                            )
                        }
                    }
                    if (compact) {
                        AppIcon(Element.PREVIEW, Icons.Default.Visibility, "预览", actionsEnabled, compact = true, onClick = showPreview)
                    } else Sized(Element.PREVIEW) {
                        TextButton(
                            enabled = actionsEnabled,
                            onClick = showPreview,
                        ) { Text("预览") }
                    }
                }
                state.threadFailures[thread.id]?.let { reason ->
                    Notice(reason, NoticeTone.ERROR, Modifier.testTag("threadFailure:${thread.id}"))
                }
            }
            item(key = "section:new", contentType = "section") {
                Sized(Element.LIST_HEADER) { Text("新建对话 · ${state.newThreads.size}", style = MaterialTheme.typography.titleSmall) }
            }
            items(state.newThreads, key = { "thread:${it.id}" }, contentType = { "thread" }) {
                row(it, true)
            }
            item(key = "section:ready", contentType = "section") {
                Sized(Element.LIST_HEADER) { Text("已就绪 · ${state.threads.size}", style = MaterialTheme.typography.titleSmall) }
            }
            items(state.threads, key = { "thread:${it.id}" }, contentType = { "thread" }) {
                row(it, false)
            }
            if (state.newThreads.isEmpty() && state.threads.isEmpty() && !state.loadingThreads && !state.creatingThread) {
                item(key = "empty", contentType = "empty") { Text("暂无历史会话") }
            }
            if (state.threadsCursor != null && onMore != null) {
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
internal fun ScaledMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable () -> Unit) =
    Sized(Element.DROPDOWN) {
        DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest) { content() }
    }

@Composable
private fun ThreadConfigurationFields(
    state: HistoryState,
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
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = options.isNotEmpty(),
            shape = RectangleShape,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("$label：${value?.let { options[it] ?: it } ?: "服务端默认"}")
        }
        ScaledMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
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

private val ConnectionStatus.label: String
    get() = when (this) {
        ConnectionStatus.DISCONNECTED -> "未连接"
        ConnectionStatus.CONNECTING -> "连接中"
        ConnectionStatus.INITIALIZING -> "初始化中"
        ConnectionStatus.RECONNECTING -> "等待重连"
        ConnectionStatus.RESTORING -> "恢复会话中"
        ConnectionStatus.CONNECTED -> "已连接"
        ConnectionStatus.ERROR -> "连接失败"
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
        if (state.connection != ConnectionStatus.DISCONNECTED && state.connection != ConnectionStatus.ERROR) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${state.connection.label} · ${state.endpoint}", modifier = Modifier.weight(1f))
                Sized(Element.CONNECT) {
                    OutlinedButton(onClick = onDisconnect, shape = RectangleShape) {
                        Text(if (state.connection == ConnectionStatus.CONNECTED) "断开连接" else "取消")
                    }
                }
            }
            return@Column
        }
        val migration = AppServerEndpoint.migration(endpoint)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Sized(Element.ENDPOINT) {
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = onEndpointChange,
                    modifier = Modifier.weight(1f).testTag("endpoint"),
                    singleLine = true,
                    shape = RectangleShape,
                    label = { Text("app-server 地址") },
                    placeholder = { Text("ws://127.0.0.1:8787") },
                )
            }
            Spacer(Modifier.width(8.dp))
            Sized(Element.CONNECT) {
                Button(
                    onClick = onConnect,
                    enabled = migration == null,
                    shape = RectangleShape,
                ) {
                    Text("连接")
                }
            }
        }
        Sized(Element.TOKEN) {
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
        }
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
            .semantics { contentDescription = "连接状态：${status.label}" }
            .padding(horizontal = 12.dp)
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
            Sized(Element.INPUT) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.weight(1f).testTag("composer").touchHeight(),
                    minLines = 1,
                    maxLines = 4,
                    shape = RectangleShape,
                    placeholder = { Text(if (busy) "可插话；留空则中断" else "输入消息") },
                )
            }
            Spacer(Modifier.width(8.dp))
            AppIcon(
                Element.SEND, if (busy && draft.isBlank()) Icons.Default.Stop else Icons.Default.Send,
                if (!busy) "发送" else if (draft.isBlank()) "中断" else "插话",
                enabled = enabled && (busy || draft.isNotBlank()), onClick = onSend,
            )
        }
    }
}
