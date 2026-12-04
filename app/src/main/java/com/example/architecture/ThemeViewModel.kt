package com.example.architecture

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.architecture.domain.AppTheme
import com.example.architecture.domain.ThemeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class ThemeViewModel @Inject constructor(private val repository: ThemeRepository) : ViewModel() {
    val theme = repository.theme.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppTheme.LIGHT)
    fun select(theme: AppTheme) { viewModelScope.launch { repository.setTheme(theme) } }
}
