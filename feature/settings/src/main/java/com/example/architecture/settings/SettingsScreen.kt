package com.example.architecture.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.architecture.domain.AppTheme

enum class CleanupStatus { IDLE, WORKING, CLEARED, CLEAR_FAILED, RECOVERED, RECOVERY_FAILED }

@Composable fun SettingsScreen(
    theme: AppTheme,
    onThemeSelected: (AppTheme) -> Unit,
    cleanupStatus: CleanupStatus,
    sessionAvailable: Boolean,
    onClearData: () -> Unit,
    onRetryRecovery: () -> Unit,
    onDiagnostics: (() -> Unit)? = null,
) {
    var showConfirmation by rememberSaveable { mutableStateOf(false) }
    val working = cleanupStatus == CleanupStatus.WORKING
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Appearance", style = MaterialTheme.typography.headlineMedium)
        Text("Choose a theme for this device.")
        Column(Modifier.selectableGroup()) {
            AppTheme.entries.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = theme == option, role = Role.RadioButton, onClick = { onThemeSelected(option) }), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadioButton(selected = theme == option, onClick = null)
                    Text(when (option) { AppTheme.LIGHT -> "Light"; AppTheme.DARK -> "Dark"; AppTheme.HIGH_CONTRAST -> "High contrast" })
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Text("Local data", style = MaterialTheme.typography.titleLarge)
        Text("Clear saved locations, sync history, credentials and temporary files from this device. Tracking will stop.")
        when (cleanupStatus) {
            CleanupStatus.WORKING -> Text("Clearing or recovering local data…")
            CleanupStatus.CLEARED -> Text("Local data cleared.")
            CleanupStatus.CLEAR_FAILED -> Text("Could not finish clearing local data. Some data may remain.", color = MaterialTheme.colorScheme.error)
            CleanupStatus.RECOVERED -> Text("Session is available. Check your saved data before trying to clear it again.")
            CleanupStatus.RECOVERY_FAILED -> Text("Could not recover the session. Try again or restart the app.", color = MaterialTheme.colorScheme.error)
            CleanupStatus.IDLE -> Unit
        }
        if (!sessionAvailable && !working) {
            Text("Session data is temporarily unavailable.")
            OutlinedButton(onClick = onRetryRecovery) { Text("Retry recovery") }
        }
        OutlinedButton(onClick = { showConfirmation = true }, enabled = sessionAvailable && !working) { Text("Clear local data") }
        if (onDiagnostics != null) {
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Text("Developer tools", style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = onDiagnostics) { Text("Open diagnostics") }
        }
    }
    if (showConfirmation) {
        AlertDialog(
            onDismissRequest = { showConfirmation = false },
            title = { Text("Clear local data?") },
            text = { Text("This removes saved locations, sync history, credentials and temporary files from this device and stops tracking. Data already sent to a server is not removed.") },
            confirmButton = { TextButton(enabled = sessionAvailable && !working, onClick = { showConfirmation = false; onClearData() }) { Text("Clear data") } },
            dismissButton = { TextButton(onClick = { showConfirmation = false }) { Text("Cancel") } },
        )
    }
}
