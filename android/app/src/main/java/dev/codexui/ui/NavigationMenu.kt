package dev.codexui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.touchTarget

internal enum class AppDestination(val label: String, val element: Element) {
    CHAT("新建对话", Element.NEW),
    HISTORY("对话列表", Element.HISTORY),
    CONNECTION("连接管理", Element.CONNECTION_BUTTON),
    SETTINGS("设置", Element.SETTINGS_BUTTON),
    PLUGINS("插件", Element.PLUGINS_BUTTON);

    fun available(state: ConversationState) = when (this) {
        CHAT -> state.ready && !state.pendingChoice
        HISTORY -> state.connection == ConnectionStatus.CONNECTED && !state.batchRunning
        else -> true
    }
}

@Composable
private fun MutableInteractionSource.highlight(): Color {
    val pressed by collectIsPressedAsState()
    val focused by collectIsFocusedAsState()
    return if (pressed || focused) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent
}

@Composable
internal fun NavigationIcon(
    element: Element,
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
) = Sized(element) {
    val interactions = remember { MutableInteractionSource() }
    Box(
        Modifier.size(maxOf(48.dp, touchTarget()))
            .background(interactions.highlight())
            .clickable(interactions, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = description) }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun NavigationMenu(
    destination: AppDestination,
    status: String,
    canCreate: Boolean,
    canBrowse: Boolean,
    onDismiss: () -> Unit,
    onNavigate: (AppDestination) -> Unit,
) {
    val menuFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { menuFocus.requestFocus() }
    // Keep the sheet and scrim in the same window. Neither exists while closed.
    Row(
        Modifier.fillMaxSize()
            .onPreviewKeyEvent {
                if (it.key != Key.Escape) return@onPreviewKeyEvent false
                if (it.type == KeyEventType.KeyUp) onDismiss()
                true
            }
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup(),
    ) {
        // This overload supplies the surface and insets without a draggable state.
        ModalDrawerSheet(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(0.82f).testTag("drawer")
                .semantics {
                    paneTitle = "导航菜单"
                    dismiss { onDismiss(); true }
                },
            drawerShape = RectangleShape,
            drawerContainerColor = MaterialTheme.colorScheme.surface,
            drawerTonalElevation = 0.dp,
        ) {
            // Only five fixed actions. A scrollable column also handles large fonts.
            Column(Modifier.fillMaxSize().testTag("drawerList").verticalScroll(rememberScrollState())) {
                Text(
                    status,
                    modifier = Modifier.focusRequester(menuFocus).focusable().padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (target in AppDestination.entries) {
                    val enabled = when (target) {
                        AppDestination.CHAT -> canCreate
                        AppDestination.HISTORY -> canBrowse
                        else -> true
                    }
                    val current = target != AppDestination.CHAT && target == destination
                    Sized(target.element) {
                        val interactions = remember { MutableInteractionSource() }
                        val colors = MaterialTheme.colorScheme
                        Box(
                            Modifier.fillMaxWidth().testTag("drawer:${target.label}")
                                .background(interactions.highlight())
                                .selectable(
                                    selected = current, enabled = enabled, role = Role.Button,
                                    interactionSource = interactions, indication = null,
                                ) { onNavigate(target) }
                                .heightIn(min = maxOf(48.dp, touchTarget()))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                target.label,
                                color = when {
                                    !enabled -> colors.onSurface.copy(alpha = 0.38f)
                                    current -> colors.primary
                                    else -> colors.onSurface
                                },
                                fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
        }
        Box(
            Modifier.weight(1f).fillMaxHeight().testTag("drawerScrim")
                .background(DrawerDefaults.scrimColor)
                .semantics { contentDescription = "关闭菜单" }
                .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onDismiss),
        )
    }
}
