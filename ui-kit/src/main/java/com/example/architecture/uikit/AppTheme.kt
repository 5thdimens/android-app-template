package com.example.architecture.uikit

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val light = lightColorScheme(primary = Color(0xFF245FA8))
private val dark = darkColorScheme(primary = Color(0xFFA7C8FF))
private val contrast = darkColorScheme(primary = Color.Yellow, background = Color.Black, surface = Color.Black, onBackground = Color.White, onSurface = Color.White)
@Composable fun AppTheme(darkMode: Boolean, highContrast: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (highContrast) contrast else if (darkMode) dark else light, content = content)
}
