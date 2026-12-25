package me.shadow.antimatter.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

private val DarkColorScheme = darkColorScheme(
    background = 0xFF101010.toInt(),
    surface = 0xFF121212.toInt(),
    onSurface = 0xFFFFFFFF.toInt(),
    primary = 0xFFBB86FC.toInt(),
)

private val LightColorScheme = lightColorScheme(
    background = 0xFFFFFFFF.toInt(),
    surface = 0xFFFFFFFF.toInt(),
    onSurface = 0xFF000000.toInt(),
    primary = 0xFF6200EE.toInt(),
)

@Composable
fun AntimatterTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = remember {
        if (darkTheme) DarkColorScheme else LightColorScheme
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
