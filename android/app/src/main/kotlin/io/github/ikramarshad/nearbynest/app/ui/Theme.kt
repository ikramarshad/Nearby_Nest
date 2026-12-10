package io.github.ikramarshad.nearbynest.app.ui

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Bg = Color(0xFF15171A)
val Surface = Color(0xFF1E2125)
val Surface2 = Color(0xFF272B30)
val Accent = Color(0xFF2BB3A3)
val Muted = Color(0xFFB0B6BD)
val Danger = Color(0xFFE5735F)
val Warn = Color(0xFFE8B04B)
val Ok = Color(0xFF6BCB77)

private val scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF0D1F1D),
    secondary = Accent,
    background = Bg,
    onBackground = Color(0xFFE8EAED),
    surface = Surface,
    onSurface = Color(0xFFE8EAED),
    surfaceVariant = Surface2,
    onSurfaceVariant = Muted,
    surfaceContainerHigh = Surface2,
    surfaceContainer = Surface,
    error = Danger,
    outline = Color(0xFF33383E),
)

val TextColor = Color(0xFFE8EAED)

/** Dark theme. Text outside cards defaults to light text (Compose otherwise falls back to black). */
@Composable
fun NestTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme) {
    CompositionLocalProvider(LocalContentColor provides TextColor, content = content)
}
