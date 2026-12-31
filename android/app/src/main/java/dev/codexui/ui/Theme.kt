package dev.codexui.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.codexui.ui.controls.PressColor

// Keep the speaker hierarchy independent of the action color: secondaryContainer
// is always light (user), primaryContainer always dark (assistant). Controls,
// field labels and outlines still need to invert with the system theme.
private val LightColors = lightColorScheme(
    primary = Color(0xFF425362),
    onPrimary = Color(0xFFF5F7F8),
    primaryContainer = Color(0xFF424C56),
    onPrimaryContainer = Color(0xFFF1F4F6),
    secondary = Color(0xFF356569),
    onSecondary = Color(0xFFF4F8F8),
    secondaryContainer = Color(0xFFE3E7EA),
    onSecondaryContainer = Color(0xFF27313A),
    tertiary = Color(0xFF805C21),
    onTertiary = Color(0xFFFFF8EC),
    tertiaryContainer = Color(0xFFF7E9CD),
    onTertiaryContainer = Color(0xFF634718),
    error = Color(0xFF8C4549),
    onError = Color(0xFFFFF6F6),
    errorContainer = Color(0xFFF3E4E4),
    onErrorContainer = Color(0xFF6C3438),
    background = Color(0xFFF7F8F8),
    onBackground = Color(0xFF20262A),
    surface = Color(0xFFF7F8F8),
    onSurface = Color(0xFF20262A),
    surfaceContainerLow = Color(0xFFF1F4F5),
    surfaceContainer = Color(0xFFEDF1F3),
    surfaceContainerHigh = Color(0xFFE9EEF0),
    surfaceContainerHighest = Color(0xFFE0E6E9),
    surfaceVariant = Color(0xFFE0EDEF),
    onSurfaceVariant = Color(0xFF294348),
    outline = Color(0xFF6F7A82),
    outlineVariant = Color(0xFFBCC7CC),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB9CFDE),
    onPrimary = Color(0xFF172731),
    primaryContainer = Color(0xFF37414B),
    onPrimaryContainer = Color(0xFFE7ECF0),
    secondary = Color(0xFF99C6C4),
    onSecondary = Color(0xFF112B2B),
    secondaryContainer = Color(0xFFC7CED3),
    onSecondaryContainer = Color(0xFF273139),
    tertiary = Color(0xFFE4C18B),
    onTertiary = Color(0xFF392912),
    tertiaryContainer = Color(0xFF49391F),
    onTertiaryContainer = Color(0xFFF4DEB6),
    error = Color(0xFFE5A5A5),
    onError = Color(0xFF3B1114),
    errorContainer = Color(0xFF522326),
    onErrorContainer = Color(0xFFF7DADB),
    background = Color(0xFF101416),
    onBackground = Color(0xFFE8EDF0),
    surface = Color(0xFF171C1F),
    onSurface = Color(0xFFE8EDF0),
    surfaceContainerLowest = Color(0xFF12171A),
    surfaceContainerLow = Color(0xFF1B2125),
    surfaceContainer = Color(0xFF20272C),
    surfaceContainerHigh = Color(0xFF262E34),
    surfaceContainerHighest = Color(0xFF303943),
    surfaceVariant = Color(0xFF25383C),
    onSurfaceVariant = Color(0xFFD8E9EC),
    outline = Color(0xFF89959D),
    outlineVariant = Color(0xFF47545B),
)

private val Square = RoundedCornerShape(0.dp)
private val FlatShapes = Shapes(
    extraSmall = Square,
    small = Square,
    medium = Square,
    large = Square,
    extraLarge = Square,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CodexUiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        shapes = FlatShapes,
    ) {
        val ink = MaterialTheme.colorScheme.onSurface
        CompositionLocalProvider(
            LocalRippleConfiguration provides null,
            LocalOverscrollConfiguration provides null,
            LocalIndication provides remember(ink) { PressColor(ink) },
            content = content,
        )
    }
}
