package dev.codexui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.TokenUsage
import dev.codexui.ui.settings.ModelSelection
import dev.codexui.ui.settings.modelSelection
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Only mounted surfaces collect. Initialize from the current snapshot on entry,
// not a replay left over from the last visit to this screen.
@Composable
internal fun <T> StateFlow<ConversationState>.surface(project: (ConversationState) -> T) =
    remember(this, project) { map { project(it) }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = remember(this, project) { project(value) })

internal data class ShellState(
    val endpoint: String,
    val threadId: String?,
    val connection: ConnectionStatus,
    val connectionMessage: String?,
    val ready: Boolean,
    val pendingChoice: Boolean,
    val loadingModels: Boolean,
    val creatingThread: Boolean,
    val resumeFailed: Boolean,
    val deliveryUncertain: Boolean,
    val selecting: Boolean,
    val batchRunning: Boolean,
    val requests: List<ServerRequest>,
)

internal fun ConversationState.shellState() = ShellState(
    endpoint, threadId, connection, connectionMessage, ready, pendingChoice,
    pendingChoice && loadingModels, creatingThread, resumeFailed, deliveryUncertain,
    checkedThreads.isNotEmpty() && !batchRunning, batchRunning, requests,
)

internal data class ComposerState(val busy: Boolean, val canSend: Boolean, val canInterrupt: Boolean)

internal fun ConversationState.composerState() =
    ComposerState(busy, canSend, ready && busy && turnId != null && !resumeFailed)

internal data class SettingsState(
    val endpoint: String,
    val threadId: String?,
    val connection: ConnectionStatus,
    val selection: ModelSelection,
    val active: Boolean,
    val usage: TokenUsage?,
    val cwd: String?,
    val turnCount: Int,
    val knownTurnCount: Int?,
)

internal fun ConversationState.settingsState() = SettingsState(
    endpoint, threadId, connection, modelSelection(),
    connection == ConnectionStatus.CONNECTED && !resumeFailed && !creatingThread && threadId != null,
    usage, cwd, turnCount, knownTurnCount,
)
