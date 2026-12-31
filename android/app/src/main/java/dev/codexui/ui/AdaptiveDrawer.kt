package dev.codexui.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.codexui.domain.ConnectionStatus
import dev.codexui.plugin.PluginDefinition
import dev.codexui.plugin.ShortcutSlot
import dev.codexui.plugin.links
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized
import dev.codexui.ui.settings.label
import dev.codexui.ui.settings.touchTarget
import kotlinx.coroutines.flow.StateFlow

internal enum class DrawerAction(val label: String, val icon: ImageVector, val element: Element) {
    NEW("新建对话", Icons.Default.Add, Element.NEW),
    HISTORY("对话列表", Icons.Default.List, Element.HISTORY),
    CONNECTION("连接管理", Icons.Default.Link, Element.CONNECTION_BUTTON),
    SETTINGS("设置", Icons.Default.Settings, Element.SETTINGS_BUTTON),
    PLUGINS("插件", Icons.Default.Extension, Element.PLUGINS_BUTTON),
}

@Composable
internal fun AdaptiveDrawer(
    drawer: DrawerState,
    state: ShellState,
    selected: DrawerAction?,
    plugins: StateFlow<List<PluginDefinition>>,
    navigate: (DrawerAction, String?) -> Unit,
    content: @Composable () -> Unit,
) {
    ModalNavigationDrawer(
        drawerState = drawer,
        // Let horizontal code scrolling own the gesture when the drawer is closed.
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(.86f).fillMaxHeight().testTag("drawer"),
                drawerShape = RectangleShape,
                drawerContainerColor = MaterialTheme.colorScheme.surface,
            ) {
                // Keep only the sheet for measurement while hidden. Don't subscribe
                // to scripts, compose grid cells or read animation offsets per frame.
                val visible by remember(drawer) {
                    derivedStateOf { drawer.isOpen || drawer.targetValue == DrawerValue.Open || drawer.isAnimationRunning }
                }
                if (visible) {
                    val definitions by plugins.collectAsStateWithLifecycle()
                    val links = remember(definitions) { definitions.links(ShortcutSlot.DRAWER) }
                    countCommit("drawer")
                    val connected = state.connection == ConnectionStatus.CONNECTED
                    val em = with(LocalDensity.current) { MaterialTheme.typography.labelMedium.fontSize.toDp() }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(maxOf(76.dp, touchTarget(), em * 4 + 16.dp)),
                        modifier = Modifier.fillMaxSize().testTag("drawerList"),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                            Column(Modifier.padding(vertical = 8.dp)) {
                                Text("Codex UI", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    if (connected) state.connection.label else "${state.connection.label} · 连接后可新建和查看对话",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(DrawerAction.entries, key = { it.name }) { action ->
                            val enabled = when (action) {
                                DrawerAction.NEW -> state.ready && !state.pendingChoice
                                DrawerAction.HISTORY -> connected && !state.batchRunning
                                else -> true
                            }
                            Sized(action.element) {
                                Tile(action.label, action.icon, "drawer:${action.label}", selected == action, enabled) {
                                    navigate(action, null)
                                }
                            }
                        }
                        if (links.isNotEmpty()) {
                            item(key = "shortcuts", span = { GridItemSpan(maxLineSpan) }) {
                                Text("插件快捷入口", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelMedium)
                            }
                            items(links, key = { "plugin:${it.id}" }) { link ->
                                Sized(Element.PLUGINS_BUTTON) {
                                    Tile(link.title, Icons.Default.Code, "drawerPlugin:${link.id}") {
                                        navigate(DrawerAction.PLUGINS, link.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        content = content,
    )
}

@Composable
private fun Tile(
    title: String, icon: ImageVector, tag: String, selected: Boolean = false, enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .selectable(selected, enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() }),
        color = if (selected) colors.primaryContainer else colors.surfaceContainer,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            selected -> colors.onPrimaryContainer
            else -> colors.onSurface
        },
    ) {
        Column(
            Modifier.heightIn(min = maxOf(76.dp, touchTarget())).padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(title, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
