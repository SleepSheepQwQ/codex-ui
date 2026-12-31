package dev.codexui.ui

import android.view.View
import android.view.ViewParent
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy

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

// WindowManager animates FLAG_DIM_BEHIND independently of windowAnimations.
// Draw the scrim and the panel in the same buffer, including on dismissal.
@Composable
private fun ConfigureDialogWindow() {
    val view = LocalView.current
    SideEffect {
        var parent: ViewParent? = view.parent
        while (parent != null) {
            if (parent is DialogWindowProvider) {
                val window = parent.window
                window.setWindowAnimations(0)
                val dim = WindowManager.LayoutParams.FLAG_DIM_BEHIND
                if (window.attributes.flags and dim != 0) window.clearFlags(dim)
                break
            }
            parent = (parent as? View)?.parent
        }
    }
}

@Composable
private fun dialogFrame(insets: PaddingValues, onDismissRequest: () -> Unit): Modifier {
    val dismiss by rememberUpdatedState(onDismissRequest)
    var panel by remember { mutableStateOf<Rect?>(null) }
    return Modifier.fillMaxSize()
        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
        .testTag("dialogScrim")
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                // Leave text selection, scrolling and taps on empty panel space alone.
                if (panel?.contains(down.position) != false) return@awaitEachGesture
                down.consume()
                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                up.consume()
                if (panel?.contains(up.position) == false) dismiss()
            }
        }
        .imePadding().padding(insets).wrapContentSize()
        .onGloballyPositioned { panel = it.boundsInRoot() }
}

@Composable
internal fun InstantAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = securePolicy),
        modifier = dialogFrame(PaddingValues(horizontal = 16.dp), onDismissRequest),
        shape = RectangleShape,
        title = {
            ConfigureDialogWindow()
            title()
        },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

@Composable
internal fun InstantEditorDialog(onDismissRequest: () -> Unit, content: @Composable (Modifier) -> Unit) {
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ConfigureDialogWindow()
        content(dialogFrame(PaddingValues(12.dp), onDismissRequest))
    }
}
