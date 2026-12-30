package dev.codexui.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private data class Screen(val system: Density, val scale: DisplayScale)
private val LocalScreen = compositionLocalOf<Screen?> { null }

@Composable
internal fun currentDisplay(): DisplayScale = LocalScreen.current?.scale ?: DisplayScale()

// Express a physical touch target in the current element's scaled density.
@Composable
internal fun touchTarget(): Dp {
    val system = LocalScreen.current?.system ?: LocalDensity.current
    return (48f * system.density / LocalDensity.current.density).dp
}

@Composable
internal fun Modifier.touchHeight(): Modifier = heightIn(min = touchTarget())

@Composable
internal fun AppDisplay(content: @Composable (openDisplay: () -> Unit) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { context.getSharedPreferences("display_scale", Context.MODE_PRIVATE) }
    var saved by remember(store) { mutableStateOf(DisplayScale.decode(store.all)) }
    var draft by remember { mutableStateOf<DisplayScale?>(null) }
    DisplayLayout(draft ?: saved) { content { draft = saved } }
    // Keep the editor controls at the system size, including Reset, even if
    // the user is previewing very large text in a small window.
    draft?.let { current ->
        DisplayEditor(
            current, onChange = { draft = it }, onCancel = { draft = null },
            onSave = {
                val edit = store.edit().clear()
                current.encode().forEach { (key, value) -> edit.putInt(key, value) }
                edit.apply()
                saved = current
                draft = null
            },
        )
    }
}

@Composable
internal fun DisplayLayout(scale: DisplayScale, content: @Composable () -> Unit) {
    val system = LocalDensity.current
    val config = LocalConfiguration.current
    val resolved = scale.resolve(config.screenWidthDp, config.screenHeightDp, system.fontScale)
    CompositionLocalProvider(LocalScreen provides Screen(system, resolved)) {
        Sized(null, content)
    }
}

// Always derive from the original device density. A nested override (e.g.
// output in a command) must not inherit its parent's local percentage.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Sized(element: Element?, content: @Composable () -> Unit) {
    val screen = LocalScreen.current
    if (screen == null) {
        content()
        return
    }
    val (system, scale) = screen
    val controls = scale.controls / 100f * scale.factor(element)
    // Most rows inherit the device scale. Do not install a new density and
    // touch-size provider for each of them. A scaled parent must still be
    // reset when its child intentionally uses the original system size.
    // Never switch the root, editor or input between composition sites: they
    // own remembered UI state that must survive a change of scale.
    val inherited = LocalDensity.current
    val target = (48f / controls.coerceAtMost(1f)).dp
    val density = remember(system, controls, scale.text, scale.controls) {
        Density(system.density * controls, system.fontScale * scale.text / scale.controls)
    }
    if ((element == Element.REPLY || element == Element.USER || element == Element.OUTPUT ||
            element == Element.ACTIVITY || element == Element.SPEAKER) &&
        inherited.density == density.density && inherited.fontScale == density.fontScale &&
        LocalMinimumInteractiveComponentSize.current == target) {
        content()
        return
    }
    CompositionLocalProvider(
        LocalDensity provides density,
        LocalMinimumInteractiveComponentSize provides target,
        content = content,
    )
}
