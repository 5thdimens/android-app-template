package com.example.architecture

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.architecture.data.AsyncDiagnosticSink
import com.example.architecture.data.EncryptedDiagnosticJournal
import com.example.architecture.domain.*
import com.example.architecture.foundation.*
import com.example.architecture.session.SessionRuntime
import com.example.architecture.telemetry.DiagnosticExport
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface DebugToolsDependencies {
    fun jobs(): JobMonitor
    fun durableJobs(): DurableJobMonitor
    fun scheduler(): JobScheduler
    fun repository(): LocationRepository
    fun config(): OperationalConfigPort
    fun journal(): EncryptedDiagnosticJournal
    fun sink(): AsyncDiagnosticSink
    fun diagnostics(): Diagnostics
}

private suspend fun readDiagnostics(deps: DebugToolsDependencies): AppResult<List<RecordedDiagnostic>> {
    val flushed = deps.sink().flush()
    return if (flushed is AppResult.Failure) flushed else deps.journal().readAll()
}

internal suspend fun exportDiagnostics(context: Context, uri: Uri, deps: DebugToolsDependencies): Boolean {
    if (uri.scheme != "content") return false
    val records = when (val result = readDiagnostics(deps)) {
        is AppResult.Failure -> return false
        is AppResult.Success -> result.value
    }
    return withContext(Dispatchers.IO) {
        try {
            val output = context.contentResolver.openOutputStream(uri, "wt") ?: return@withContext false
            output.bufferedWriter(Charsets.UTF_8).use { it.write(DiagnosticExport.format(records)) }
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
}

/** Debug-only destination. No exported component or implicit deep link opens this screen. */
@Composable
internal fun DebugToolsRoute(theme: AppTheme, onThemeSelected: (AppTheme) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val deps = remember { EntryPointAccessors.fromApplication(context.applicationContext, DebugToolsDependencies::class.java) }
    val scope = rememberCoroutineScope()
    val available by SessionRuntime.gate.isOpen.collectAsStateWithLifecycle()
    val flags by deps.config().flags.collectAsStateWithLifecycle()
    var jobError by remember { mutableStateOf(false) }
    val jobFlow = remember { deps.jobs().observeJobs().onEach { jobError = false }.catch { jobError = true; emit(emptyList()) } }
    val jobs by jobFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    var durableJobError by remember { mutableStateOf(false) }
    val durableJobFlow = remember { deps.durableJobs().observeJobs().onEach { durableJobError = false }.catch { durableJobError = true; emit(emptyList()) } }
    val durableJobs by durableJobFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    var records by remember { mutableStateOf<List<RecordedDiagnostic>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun refresh() {
        scope.launch {
            busy = true
            when (val result = readDiagnostics(deps)) {
                is AppResult.Success -> { records = result.value.takeLast(50); message = null }
                is AppResult.Failure -> message = "Could not read diagnostics. Try again."
            }
            busy = false
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/tab-separated-values")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            message = if (exportDiagnostics(context, uri, deps)) "Diagnostics exported." else "Could not export diagnostics. Try again."
            busy = false
        }
    }
    LaunchedEffect(Unit) { refresh() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack) { Text("Back to settings") }
        Text("Internal diagnostics", style = MaterialTheme.typography.headlineMedium)
        Text("Debug build only. Use synthetic locations and share diagnostic files only with trusted recipients.")
        HorizontalDivider()
        Text("Theme", style = MaterialTheme.typography.titleLarge)
        Column(Modifier.selectableGroup()) {
            AppTheme.entries.forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = theme == option, role = Role.RadioButton, onClick = { onThemeSelected(option) }), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = theme == option, onClick = null)
                    Text(when (option) { AppTheme.LIGHT -> "Light"; AppTheme.DARK -> "Dark"; AppTheme.HIGH_CONTRAST -> "High contrast" })
                }
            }
        }
        Text("Theme tokens", style = MaterialTheme.typography.titleMedium)
        Surface(color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
            Text("Primary / on primary", Modifier.fillMaxWidth().padding(12.dp))
        }
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
            Text("Surface variant / on surface variant", Modifier.fillMaxWidth().padding(12.dp))
        }
        HorizontalDivider()
        Text("Sync jobs", style = MaterialTheme.typography.titleLarge)
        if (!available) Text("Session data is temporarily unavailable.")
        else if (jobError) Text("Could not load sync jobs.", color = MaterialTheme.colorScheme.error)
        else if (jobs.isEmpty()) Text("No sync jobs.")
        else jobs.groupingBy { it.state }.eachCount().forEach { (state, count) -> Text("${state.name.replace('_', ' ')}: $count") }
        if (!flags.jobsEnabled) Text("Sync is disabled by configuration.")
        OutlinedButton(enabled = available && flags.jobsEnabled && !busy, onClick = {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val generation = SessionRuntime.gate.openGeneration() ?: return@launch
                val result = SessionRuntime.gate.withPermitForGeneration(generation) { deps.scheduler().scheduleSync() }
                message = if (result is AppResult.Success && result.value is AppResult.Success) "Sync scheduled." else "Could not schedule sync."
            }
        }) { Text("Schedule sync") }
        OutlinedButton(enabled = available && !busy, onClick = {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val generation = SessionRuntime.gate.openGeneration() ?: return@launch
                val result = SessionRuntime.gate.withPermitForGeneration(generation) {
                    deps.repository().record(LocationSample(51.5074, -0.1278, System.currentTimeMillis(), SampleSource.DEMO))
                }
                message = if (result is AppResult.Success && result.value is AppResult.Success) "Synthetic location saved." else "Could not save synthetic location."
            }
        }) { Text("Add synthetic location") }
        HorizontalDivider()
        Text("Durable jobs", style = MaterialTheme.typography.titleLarge)
        if (!available) Text("Session data is temporarily unavailable.")
        else if (durableJobError) Text("Could not load durable jobs.", color = MaterialTheme.colorScheme.error)
        else if (durableJobs.isEmpty()) Text("No durable jobs.")
        else {
            Text("Showing the latest ${minOf(durableJobs.size, 20)} of ${durableJobs.size} jobs.")
            durableJobs.take(20).forEach { job ->
                Text("${job.type} · ${job.state.name.replace('_', ' ')} · attempt ${job.attempts}/${job.maxAttempts}" +
                    (job.lastErrorCode?.let { " · $it" } ?: ""))
            }
        }
        HorizontalDivider()
        Text("Diagnostic events", style = MaterialTheme.typography.titleLarge)
        Text("Export includes event types, times, reasons and attempt counts. It does not include location coordinates or credentials.")
        if (records.isEmpty()) Text("No diagnostic events loaded.")
        else records.asReversed().forEach { record ->
            Text("${record.timestampMillis} · ${record.event.type.name.replace('_', ' ')}" + (record.event.reason?.let { " · ${it.name.replace('_', ' ')}" } ?: "") + (record.event.attempt?.let { " · attempt $it" } ?: ""))
        }
        message?.let { Text(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !busy, onClick = ::refresh) { Text("Refresh") }
            Button(enabled = !busy, onClick = { export.launch("diagnostics.tsv") }) { Text("Export") }
        }
    }
}
