package me.shadow.antimatter.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

private val DarkColorScheme = darkColorScheme(
    background = 0xFF101010.toInt().toLong(),
    surface = 0xFF121212.toInt().toLong(),
    onSurface = 0xFFFFFFFF.toInt().toLong(),
    primary = 0xFFBB86FC.toInt().toLong(),
)

private val LightColorScheme = lightColorScheme(
    background = 0xFFFFFFFF.toInt().toLong(),
    surface = 0xFFFFFFFF.toInt().toLong(),
    onSurface = 0xFF000000.toInt().toLong(),
    primary = 0xFF6200EE.toInt().toLong(),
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
