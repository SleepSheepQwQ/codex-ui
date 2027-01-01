package dev.codexui.ui.controls

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.codexui.ui.settings.touchTarget

// Keep label, border and editor at fixed positions even on the first keystroke.
// BasicTextField still owns selection, scrolling, the IME and password semantics.
@Composable
private fun FieldFrame(
    source: MutableInteractionSource,
    empty: Boolean,
    label: (@Composable () -> Unit)?,
    placeholder: (@Composable () -> Unit)?,
    supportingText: (@Composable () -> Unit)?,
    editor: @Composable () -> Unit,
) {
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(
        Modifier.fillMaxWidth().heightIn(min = maxOf(56.dp, touchTarget()))
            .border(1.dp, if (focused) colors.primary else colors.outline)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
            if (label != null) ProvideTextStyle(typography.bodySmall, label)
            Box(Modifier.fillMaxWidth()) {
                if (empty && placeholder != null) ProvideTextStyle(typography.bodyLarge, placeholder)
                editor()
            }
            if (supportingText != null) ProvideTextStyle(typography.bodySmall, supportingText)
        }
    }
}

@Composable
internal fun OutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
    label: @Composable () -> Unit,
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val source = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value, onValueChange, modifier,
        singleLine = singleLine, minLines = minLines, maxLines = maxLines,
        keyboardOptions = keyboardOptions, visualTransformation = visualTransformation,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary), interactionSource = source,
    ) { FieldFrame(source, value.isEmpty(), label, placeholder, supportingText, it) }
}

@Composable
internal fun ComposerField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier,
    placeholder: @Composable () -> Unit,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val source = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value, onValueChange, modifier, maxLines = 4,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary), interactionSource = source,
    ) { FieldFrame(source, value.text.isEmpty(), null, placeholder, null, it) }
}
