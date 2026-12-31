package dev.codexui.ui.controls

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material3.Button as MaterialButton
import androidx.compose.material3.DropdownMenuItem as MaterialMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton as MaterialIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton as MaterialOutlinedButton
import androidx.compose.material3.TextButton as MaterialTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.codexui.ui.settings.touchTarget
import kotlinx.coroutines.launch

// Foundation creates a node lazily for clickable list items. Invalidate paint
// only; a press must never cause an extra measurement or move the target.
internal data class PressColor(val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = PressNode(interactionSource, color)

    class PressNode(private val source: InteractionSource, private val color: Color) :
        Modifier.Node(), DrawModifierNode {
        private var alpha = 0f

        override fun onAttach() {
            alpha = 0f
            coroutineScope.launch {
                val active = mutableSetOf<Interaction>()
                source.interactions.collect { event ->
                    when (event) {
                        is PressInteraction.Press, is FocusInteraction.Focus, is HoverInteraction.Enter -> active.add(event)
                        is PressInteraction.Cancel -> active.remove(event.press)
                        is PressInteraction.Release -> active.remove(event.press)
                        is FocusInteraction.Unfocus -> active.remove(event.focus)
                        is HoverInteraction.Exit -> active.remove(event.enter)
                    }
                    val next = when {
                        active.any { it is PressInteraction.Press } -> 0.18f
                        active.isNotEmpty() -> 0.10f
                        else -> 0f
                    }
                    if (next != alpha) {
                        alpha = next
                        invalidateDraw()
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (alpha > 0f) drawRect(color, alpha = alpha)
        }
    }
}

// Material buttons use their own ripple instead of LocalIndication. Share
// their interaction stream with the same flat feedback used by list rows.
@Composable
private fun Modifier.feedback(source: MutableInteractionSource): Modifier {
    val min = touchTarget()
    return sizeIn(minWidth = min, minHeight = min).indication(source, LocalIndication.current)
}

@Composable
internal fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    MaterialButton(onClick, modifier.feedback(source), enabled, shape, elevation = null,
        interactionSource = source, content = content)
}

@Composable
internal fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    MaterialOutlinedButton(onClick, modifier.feedback(source), enabled, shape, elevation = null,
        interactionSource = source, content = content)
}

@Composable
internal fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    MaterialTextButton(onClick, modifier.feedback(source), enabled, RectangleShape, elevation = null,
        interactionSource = source, content = content)
}

@Composable
internal fun IconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    MaterialIconButton(onClick, modifier.feedback(source), enabled, interactionSource = source, content = content)
}

@Composable
internal fun DropdownMenuItem(text: @Composable () -> Unit, onClick: () -> Unit, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    MaterialMenuItem(text, onClick, Modifier.feedback(source), enabled = enabled, interactionSource = source)
}

@Composable
internal fun Checkbox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val target = if (onCheckedChange == null) modifier else modifier
        .size(maxOf(48.dp, touchTarget()))
        .toggleable(checked, enabled, Role.Checkbox, onCheckedChange)
    Box(target, contentAlignment = Alignment.Center) {
        Icon(
            if (checked) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                checked -> colors.primary
                else -> colors.onSurfaceVariant
            },
        )
    }
}
