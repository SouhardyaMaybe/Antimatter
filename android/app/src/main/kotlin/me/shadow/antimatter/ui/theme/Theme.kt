package me.shadow.antimatter.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    background = Color(0xFF101010.toInt().toLong()),
    surface = Color(0xFF121212.toInt().toLong()),
    onSurface = Color(0xFFFFFFFF.toInt().toLong()),
    primary = Color(0xFFBB86FC.toInt().toLong()),
)

private val LightColorScheme = lightColorScheme(
    background = Color(0xFFFFFFFF.toInt().toLong()),
    surface = Color(0xFFFFFFFF.toInt().toLong()),
    onSurface = Color(0xFF000000.toInt().toLong()),
    primary = Color(0xFF6200EE.toInt().toLong()),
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
