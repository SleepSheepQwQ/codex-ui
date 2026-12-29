package dev.codexui.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.Sized

internal enum class NoticeTone { INFO, WARNING, ERROR }

@Composable
internal fun Notice(
    text: String,
    tone: NoticeTone,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit = {},
) = Sized(Element.NOTICE) {
    val colors = MaterialTheme.colorScheme
    val container = when (tone) {
        NoticeTone.INFO -> colors.surfaceVariant
        NoticeTone.WARNING -> colors.tertiaryContainer
        NoticeTone.ERROR -> colors.errorContainer
    }
    Surface(color = container, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, modifier = Modifier.weight(1f))
            action()
        }
    }
}
