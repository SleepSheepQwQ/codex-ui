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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import dev.codexui.plugin.ShortcutSlot
import dev.codexui.plugin.links
import kotlinx.coroutines.launch
import dev.codexui.state.CodexViewModel
import dev.codexui.transport.AppServerEndpoint
import dev.codexui.ui.approval.RequestDialog
import dev.codexui.ui.conversation.Conversation
import dev.codexui.ui.conversation.rememberConversationViewport
import dev.codexui.ui.plugin.PluginEditor
import dev.codexui.ui.plugin.PluginEdits
import dev.codexui.ui.settings.AppDisplay
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.SettingsHome
import dev.codexui.ui.settings.SettingsPage
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.label
import dev.codexui.ui.settings.touchHeight
import dev.codexui.ui.settings.touchTarget

// Instrumentation counts committed compositions, never messages or user data.
internal val LocalCommitProbe = staticCompositionLocalOf<((String, android.view.View) -> Unit)?> { null }

@Composable
internal inline fun countCommit(area: String) {
    LocalCommitProbe.current?.let { probe ->
        val view = LocalView.current
        SideEffect { probe(area, view) }
    }
}

@Composable
fun CodexApp(viewModel: CodexViewModel = viewModel()) {
    AppDisplay { openDisplay -> AppContent(viewModel, openDisplay) }
}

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
    countCommit("root")
    val state by viewModel.state.surface(ConversationState::shellState)
    var endpoint by remember(state.endpoint) { mutableStateOf(state.endpoint) }
    // Deliberately not saveable or persisted: the capability token only lives
    // for this connection and its automatic retries.
    var bearerToken by remember { mutableStateOf("") }
    var draft by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val settings = page != null
    val homeScroll = rememberScrollState()
    val chatViewport = rememberConversationViewport(state.endpoint, state.threadId)
    var details by rememberSaveable { mutableStateOf(true) }
    var direct by rememberSaveable { mutableStateOf(false) }
    var pluginId by rememberSaveable { mutableStateOf<String?>(null) }
    val edits = remember(page, pluginId) { PluginEdits(pluginId) }
    var history by rememberSaveable { mutableStateOf(false) }
    val connected = state.connection == ConnectionStatus.CONNECTED
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val menu: @Composable () -> Unit = {
        AppIcon(Element.DRAWER, Icons.Default.Menu, "打开菜单") { scope.launch { drawer.open() } }
    }
    val selected = when (page) {
        SettingsPage.PLUGINS -> DrawerAction.PLUGINS
        SettingsPage.CONNECTION -> DrawerAction.CONNECTION
        SettingsPage.HOME, SettingsPage.PERMISSIONS -> DrawerAction.SETTINGS
        null -> if (history) DrawerAction.HISTORY else null
    }
    val navigate: (DrawerAction, String?) -> Unit = { action, id ->
        scope.launch { drawer.close() }
        edits.change {
            if (history && state.selecting && action != DrawerAction.HISTORY) viewModel.checkThreads(emptySet())
            history = action == DrawerAction.HISTORY
            direct = action == DrawerAction.PLUGINS || action == DrawerAction.CONNECTION
            pluginId = id
            page = when (action) {
                DrawerAction.PLUGINS -> SettingsPage.PLUGINS
                DrawerAction.CONNECTION -> SettingsPage.CONNECTION
                DrawerAction.SETTINGS -> SettingsPage.HOME
                else -> null
            }
            if (action == DrawerAction.PLUGINS) edits.selectedId = id
            if (action == DrawerAction.NEW) viewModel.newThread()
        }
    }
    // A local function reference can compare equal across pages even when its
    // captured PluginEdits has changed. Give BackHandler the current lambda.
    val goBack: () -> Unit = {
        when {
            drawer.isOpen || drawer.targetValue == DrawerValue.Open -> scope.launch { drawer.close() }
            page != null -> edits.change {
                page = if (direct || page == SettingsPage.HOME) null else SettingsPage.HOME
                pluginId = null
                direct = false
            }
            history && state.selecting -> viewModel.checkThreads(emptySet())
            else -> history = false
        }
    }
    BackHandler(settings || history || drawer.isOpen || drawer.targetValue == DrawerValue.Open, onBack = goBack)

    AdaptiveDrawer(drawer, state, selected, viewModel.plugins, navigate) {
        Scaffold(
            topBar = {
                if (!settings && !history) {
                    val header by viewModel.state.surface(ConversationState::chatHeader)
                    ChatTopBar(header, menu)
                } else CenterAlignedTopAppBar(
                    title = {
                        Sized(Element.TITLE) {
                            Text(page?.title ?: "历史会话",
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    navigationIcon = menu,
                    actions = {
                        Sized(Element.STATUS) { StatusDot(state.connection) }
                        if (settings) {
                            AppIcon(Element.BACK, Icons.AutoMirrored.Filled.ArrowBack,
                                if (direct || page == SettingsPage.HOME) "返回对话" else "返回设置", onClick = goBack)
                        } else {
                            AppIcon(Element.BACK, Icons.Default.Close, if (state.selecting) "退出多选" else "返回对话", onClick = goBack)
                        }
                    },
                )
            },
            bottomBar = {
                if (!settings && !history) {
                    val controls by viewModel.state.surface(ConversationState::composerState)
                    Composer(
                        draft = draft,
                        busy = controls.busy,
                        enabled = controls.canSend || (controls.canInterrupt && draft.isBlank()),
                        onDraftChange = { draft = it },
                        onSend = {
                            if (controls.busy && draft.isBlank()) {
                                viewModel.interrupt()
                            } else {
                                val sent = draft
                                viewModel.send(sent) { if (draft == sent) draft = "" }
                            }
                        },
                    )
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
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
                            history = false
                            bearerToken = ""
                        },
                    )
                }
                if (!connected && !settings) {
                    Column(Modifier.verticalScroll(rememberScrollState())) { connectionBar() }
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
                if (connected && state.resumeFailed && !settings) {
                    Notice(
                        "原会话恢复失败，草稿仍保留。请手动选择会话或新建。",
                        NoticeTone.WARNING,
                        noticePadding,
                    ) {
                        TextButton(
                            enabled = state.ready,
                            onClick = { history = true; viewModel.refreshThreads() },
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
                    settings -> {
                        when (page) {
                            SettingsPage.HOME -> {
                                val home by viewModel.state.surface(ConversationState::settingsState)
                                val plugins by viewModel.plugins.collectAsStateWithLifecycle()
                                val running by viewModel.runningPlugins.collectAsStateWithLifecycle()
                                SettingsHome(
                                    homeScroll, details, { details = !details }, { page = it }, openDisplay, home,
                                    enabledPlugins = plugins.count { it.enabled },
                                    runningPlugins = running.size,
                                    shortcuts = remember(plugins) { plugins.links(ShortcutSlot.SETTINGS) },
                                    openPlugin = { id -> pluginId = id; page = SettingsPage.PLUGINS },
                                    selectModel = viewModel::selectModel,
                                    selectEffort = viewModel::selectEffort,
                                )
                            }
                            SettingsPage.CONNECTION -> Column(Modifier.verticalScroll(rememberScrollState())) {
                                connectionBar()
                            }
                            SettingsPage.PERMISSIONS -> Sized(Element.SETTINGS) {
                                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("审批模式：待核对")
                                    Text("沙箱范围：待核对")
                                    Text("当前版本沿用后端策略，暂不支持在这里修改权限。收到审批请求时，请逐次核对。")
                                }
                            }
                            SettingsPage.PLUGINS -> {
                                val plugins by viewModel.plugins.collectAsStateWithLifecycle()
                                val running by viewModel.runningPlugins.collectAsStateWithLifecycle()
                                val logs by viewModel.pluginLogs.collectAsStateWithLifecycle()
                                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PluginEditor(
                                        edits, plugins, running, logs,
                                        onAdd = viewModel::addPlugin,
                                        onReset = viewModel::resetPlugins,
                                        onSave = viewModel::savePlugin,
                                        onDelete = viewModel::deletePlugin,
                                        onRun = viewModel::runPlugin,
                                        onStop = viewModel::stopPlugin,
                                    )
                                }
                            }
                            null -> Unit
                        }
                    }
                    history && connected -> ThreadList(
                        state = viewModel.state.surface(HistoryState.Companion::from).value,
                        onRefresh = viewModel::refreshThreads,
                        onMore = viewModel::moreThreads,
                        onPreview = viewModel::previewThread,
                        onCheck = viewModel::checkThreads,
                        onToggleCheck = viewModel::toggleThreadCheck,
                        onProcessChecked = viewModel::processChecked,
                        onConfigure = viewModel::configureThread,
                        onSelect = remember(viewModel) { { thread: ThreadSummary -> viewModel.resumeThread(thread) { history = false } } },
                    )
                    else -> {
                        val live by viewModel.state.collectAsStateWithLifecycle()
                        if (live.endpoint == state.endpoint && live.threadId == state.threadId) {
                            Conversation(live, onOlder = viewModel::olderTurns, viewport = chatViewport)
                        }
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

@Composable
internal fun ThreadList(
    state: HistoryState,
    onRefresh: () -> Unit,
    onMore: () -> Unit,
    onPreview: (ThreadSummary, (ConversationState) -> Unit) -> Unit,
    onCheck: (Set<String>) -> Unit,
    onToggleCheck: (String) -> Unit,
    onProcessChecked: (ThreadOperation, Set<String>) -> Unit,
    onConfigure: (String?, ThreadChoice) -> Unit,
    onSelect: (ThreadSummary) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    countCommit("history")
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
    // Keep row actions independent of the selection snapshot. Only read
    // model choices when the user actually opens the configuration dialog.
    val current by rememberUpdatedState(state)
    val configure: (ThreadSummary) -> Unit = { thread ->
        configuring = thread
        draftChoice = with(current) {
            threadChoices[thread.id]?.availableIn(models)
                ?: model?.let { ThreadChoice(it, effort).availableIn(models) }
                ?: models.firstOrNull()?.let { ThreadChoice(it.id, it.defaultEffort) }
        }
    }
    val showPreview: (ThreadSummary) -> Unit = { thread -> onPreview(thread) { preview = it } }

    Sized(Element.DIALOG) {
        preview?.let { snapshot ->
            AlertDialog(
                onDismissRequest = { preview = null },
                title = { Text("只读预览 · 最近 3 个回合") },
                text = {
                    countCommit("preview")
                    if (snapshot.items.isEmpty()) Text("暂无消息")
                    else Sized(null) { Column(Modifier.heightIn(max = 420.dp)) { Conversation(snapshot) } }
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
                                enabled = (state.newThreads.isNotEmpty() || state.threads.isNotEmpty()) && actionsEnabled,
                                onClick = {
                                    actionsExpanded = false
                                    onCheck(buildSet {
                                        state.newThreads.mapTo(this) { it.id }
                                        state.threads.mapTo(this) { it.id }
                                    })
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
                ThreadRow(
                    thread = thread, isNew = isNew, compact = compact,
                    selected = thread.id == state.threadId, checked = thread.id in state.checkedThreads,
                    selecting = selectedCount > 0, ready = state.ready, actionsEnabled = actionsEnabled,
                    hasModels = state.models.isNotEmpty(), onToggleCheck = onToggleCheck,
                    onSelect = onSelect, onConfigure = configure, onPreview = showPreview,
                )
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

// Passing booleans instead of the entire HistoryState lets unchanged rows
// skip composition when another row is checked in multi-select mode.
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ThreadRow(
    thread: ThreadSummary,
    isNew: Boolean,
    compact: Boolean,
    selected: Boolean,
    checked: Boolean,
    selecting: Boolean,
    ready: Boolean,
    actionsEnabled: Boolean,
    hasModels: Boolean,
    onToggleCheck: (String) -> Unit,
    onSelect: (ThreadSummary) -> Unit,
    onConfigure: (ThreadSummary) -> Unit,
    onPreview: (ThreadSummary) -> Unit,
) {
    countCommit("historyRow")
    val toggle = { onToggleCheck(thread.id) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (selecting) Sized(Element.CHECK) {
            // The entire cell is clickable, including the scaled glyph's margins.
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
            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            shape = RectangleShape,
            modifier = Modifier.weight(1f).testTag("threadTitle:${thread.id}")
                .combinedClickable(
                    enabled = if (selecting) actionsEnabled else ready,
                    role = Role.Button,
                    onLongClickLabel = "多选会话",
                    onLongClick = if (actionsEnabled) toggle else null,
                    onClick = { if (selecting) toggle() else onSelect(thread) },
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
                        Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Box {
            var menuExpanded by remember(thread.id) { mutableStateOf(false) }
            AppIcon(Element.MENU, Icons.Default.MoreVert, "会话菜单", actionsEnabled, compact) { menuExpanded = true }
            if (menuExpanded) ScaledMenu(expanded = true, onDismissRequest = { menuExpanded = false }) {
                DropdownMenuItem(
                    text = { Text("配置") },
                    enabled = hasModels,
                    onClick = {
                        menuExpanded = false
                        onConfigure(thread)
                    },
                )
            }
        }
        val showPreview = { onPreview(thread) }
        if (compact) {
            AppIcon(Element.PREVIEW, Icons.Default.Visibility, "预览", actionsEnabled, compact = true, onClick = showPreview)
        } else Sized(Element.PREVIEW) {
            TextButton(enabled = actionsEnabled, onClick = showPreview) { Text("预览") }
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

@Composable
private fun ConnectionBar(
    endpoint: String,
    bearerToken: String,
    state: ShellState,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTopBar(header: ChatHeader, menu: @Composable () -> Unit) {
    countCommit("top")
    Surface {
        BoxWithConstraints(
            Modifier.fillMaxWidth().windowInsetsPadding(TopAppBarDefaults.windowInsets)
                .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        ) {
            // Put metadata below the title when the menu would crowd it out.
            val em = with(LocalDensity.current) { MaterialTheme.typography.labelMedium.fontSize.toDp() }
            val compact = maxWidth < maxOf(touchTarget(), 48.dp) + em * 21
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    menu()
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Sized(Element.STATUS) {
                                StatusDot(header.connection, Modifier.padding(end = 8.dp))
                            }
                            Sized(Element.TITLE) {
                                Text(header.title, Modifier.weight(1f, fill = false).testTag("chatTitle"),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (!compact) Sized(Element.STATUS) {
                                Text(header.connection.label, Modifier.padding(start = 8.dp),
                                    style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }
                        if (!compact) ChatDetails(header)
                    }
                }
                if (compact) ChatDetails(header)
            }
        }
    }
}

@Composable
private fun StatusDot(status: ConnectionStatus, modifier: Modifier = Modifier.padding(start = 16.dp)) {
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
        modifier = modifier
            .semantics { contentDescription = "连接状态：${status.label}" }
            .width(10.dp)
            .height(10.dp),
    ) {}
}

@Composable
private fun ChatDetails(header: ChatHeader) = Sized(Element.USAGE) {
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val style = MaterialTheme.typography.labelMedium
        Text(header.details, Modifier.weight(1f).testTag("chatDetails"), style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(header.execution, Modifier.padding(start = 6.dp).testTag("chatExecution"), style = style)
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
