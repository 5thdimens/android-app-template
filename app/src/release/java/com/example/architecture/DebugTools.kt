package com.example.architecture

import androidx.compose.runtime.Composable
import com.example.architecture.domain.AppTheme

/** The internal diagnostics destination is never registered in release builds. */
@Composable
internal fun DebugToolsRoute(theme: AppTheme, onThemeSelected: (AppTheme) -> Unit, onBack: () -> Unit) = Unit
