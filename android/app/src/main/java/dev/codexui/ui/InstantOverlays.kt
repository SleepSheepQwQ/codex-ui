package dev.codexui.ui

import android.view.View
import android.view.ViewParent
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Material's menu content animates through a transition state even when the
 * caller wants a static menu. Keep the popup's positioning, focus and outside
 * dismissal, but only compose it while visible and force its content to the
 * target state.
 */
@Composable
internal fun InstantDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!expanded) return
    CompositionLocalProvider(LocalInspectionMode provides true) {
        DropdownMenu(
            expanded = true,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
        ) { content() }
    }
}

/**
 * Compose dialogs are backed by a platform window. The default dialog theme
 * can animate that window independently of Compose content, so disable it
 * before the dialog is presented. The dialog remains focusable and dismissible
 * through the normal Compose contract.
 */
@Composable
internal fun DisableDialogWindowAnimation() {
    val view = LocalView.current
    SideEffect {
        var parent: ViewParent? = view.parent
        while (parent != null) {
            if (parent is DialogWindowProvider) {
                parent.window.setWindowAnimations(0)
                break
            }
            parent = (parent as? View)?.parent
        }
    }
}
