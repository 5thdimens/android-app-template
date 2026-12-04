package com.example.architecture.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.architecture.domain.AppTheme
import com.example.architecture.domain.ThemeRepository
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore(name = "settings")
class ThemeStore(private val context: Context) : ThemeRepository {
    private val key = stringPreferencesKey("theme")
    override val theme = context.settings.data.map { preferences ->
        AppTheme.entries.firstOrNull { it.name == preferences[key] } ?: AppTheme.LIGHT
    }
    override suspend fun setTheme(theme: AppTheme) { context.settings.edit { it[key] = theme.name } }
}
