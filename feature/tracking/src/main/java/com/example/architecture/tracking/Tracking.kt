package com.example.architecture.tracking

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch

data class TrackingState(
    val samples: List<LocationSample> = emptyList(),
    val jobs: List<JobSnapshot> = emptyList(),
    val status: TrackingStatus = TrackingStatus.Stopped,
    val mode: TrackingMode = TrackingMode.BALANCED,
    val message: String? = null,
    val storageError: Boolean = false,
    val loading: Boolean = true,
    val trackingEnabled: Boolean = true,
    val sessionAvailable: Boolean = false,
)
@HiltViewModel
class TrackingViewModel @Inject constructor(
    private val repository: LocationRepository,
    monitor: JobMonitor,
    private val tracker: LocationTrackerPort,
    config: OperationalConfigPort,
    private val session: SessionAvailability,
) : ViewModel() {
    private val message = MutableStateFlow<Pair<Long, String>?>(null)
    private val currentMessage = combine(message, session.generation, session.available) { value, generation, available ->
        if (available) value?.takeIf { it.first == generation }?.second else null
    }
    private val storageError = MutableStateFlow(false)
    private val mode = MutableStateFlow(TrackingMode.BALANCED)
    private data class Records(val samples: List<LocationSample> = emptyList(), val jobs: List<JobSnapshot> = emptyList(), val available: Boolean = false, val loading: Boolean = false)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val records = session.available.flatMapLatest { available ->
        if (!available) flowOf(Records())
        else combine(
            repository.observeSamples().catch { storageError.value = true; emit(emptyList()) },
            monitor.observeJobs().catch { storageError.value = true; emit(emptyList()) },
        ) { samples, jobs -> Records(samples, jobs, available = true) }
            .onStart { emit(Records(available = true, loading = true)) }
    }
    val state = combine(records, tracker.status, mode, currentMessage, storageError) { saved, status, selectedMode, error, unavailable ->
        TrackingState(saved.samples, saved.jobs, status, when (status) { is TrackingStatus.Active -> status.mode; is TrackingStatus.Starting -> status.mode; else -> selectedMode }, error, unavailable, saved.loading, sessionAvailable = saved.available)
    }.combine(config.flags) { state, flags -> state.copy(trackingEnabled = flags.trackingEnabled) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TrackingState())
    fun selectMode(value: TrackingMode) { mode.value = value }
    fun startTracking() {
        if (tracker.start(mode.value) is AppResult.Failure) showMessage("Could not start tracking. Check location access and try again.")
    }
    fun stopTracking() { tracker.stop() }
    suspend fun recordNow(latitude: Double, longitude: Double, source: SampleSource = SampleSource.MANUAL) {
        val result = try { RecordLocation(repository)(LocationSample(latitude, longitude, System.currentTimeMillis(), source)) } catch (e: IllegalArgumentException) { null }
        if (session.available.value) showMessage(when (result) {
            is AppResult.Success -> "Location saved on this device."
            else -> "Could not complete the request. Check the saved samples before trying again."
        })
    }
    fun showMessage(text: String) { message.value = session.generation.value to text }
}

@Composable fun TrackingScreen(
    state: TrackingState,
    onCapture: () -> Unit,
    onStartTracking: () -> Unit,
    onStopTracking: () -> Unit,
    onModeSelected: (TrackingMode) -> Unit,
    onTestSample: (() -> Unit)?,
) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 24.dp)) {
        item { Text("Locations", style = MaterialTheme.typography.headlineMedium) }
        item { Text("Save a location on your device and sync it when a connection is available.") }
        if (!state.sessionAvailable) item { Text("Session data is temporarily unavailable.") }
        if (state.loading && state.sessionAvailable) item { Text("Opening saved locations…") }
        if (state.storageError) item { Text("Saved locations could not be opened. Restart the app after resolving the storage problem.", color = MaterialTheme.colorScheme.error) }
        item { Button(onClick = onCapture, enabled = !state.loading && !state.storageError && state.sessionAvailable) { Text("Capture current location") } }
        if (onTestSample != null) item { OutlinedButton(onClick = onTestSample, enabled = !state.loading && !state.storageError && state.sessionAvailable) { Text("Add test location") } }
        item { Text("Background tracking", style = MaterialTheme.typography.titleMedium) }
        item { Text("Tracking runs with a system notification until you stop it.") }
        if (!state.trackingEnabled) item { Text("Tracking is temporarily disabled.") }
        item {
            Column(Modifier.selectableGroup()) {
                TrackingMode.entries.forEach { mode ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = state.mode == mode, role = Role.RadioButton, enabled = !state.loading && !state.storageError && state.sessionAvailable && state.trackingEnabled && state.status !is TrackingStatus.Active && state.status !is TrackingStatus.Starting && state.status !is TrackingStatus.Stopping, onClick = { onModeSelected(mode) }), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = state.mode == mode, onClick = null)
                        Text(when (mode) { TrackingMode.PASSIVE -> "Passive"; TrackingMode.BALANCED -> "Balanced"; TrackingMode.HIGH_ACCURACY -> "High accuracy" })
                    }
                }
            }
        }
        item {
            when (val status = state.status) {
                TrackingStatus.Stopped -> Text("Tracking is off.")
                TrackingStatus.Stopping -> Text("Finishing saved locations…")
                is TrackingStatus.Starting -> Text("Starting tracking…")
                is TrackingStatus.Active -> Text(if (status.batterySaver) "Tracking is active; battery saver may reduce accuracy." else "Tracking is active.")
                is TrackingStatus.Failed -> Text(when (status.reason) {
                    TrackingFailure.PERMISSION -> "Location access is unavailable. Check app permissions."
                    TrackingFailure.LOCATION_DISABLED -> "Turn on location services to track."
                    TrackingFailure.SESSION_UNAVAILABLE -> "Tracking is unavailable while session data is locked."
                    TrackingFailure.DISABLED_BY_CONFIG -> "Tracking is temporarily disabled."
                    TrackingFailure.STORAGE -> "Tracking stopped because a location could not be saved."
                    TrackingFailure.PROVIDER -> "Location updates are unavailable on this device."
                    TrackingFailure.START_FAILED -> "Tracking could not start. Try again while the app is open."
                })
            }
        }
        item {
            if (state.status is TrackingStatus.Active || state.status is TrackingStatus.Starting || state.status is TrackingStatus.Stopping) OutlinedButton(onClick = onStopTracking, enabled = state.status !is TrackingStatus.Stopping) { Text("Stop tracking") }
            else Button(onClick = onStartTracking, enabled = !state.loading && !state.storageError && state.sessionAvailable && state.trackingEnabled) { Text("Start tracking") }
        }
        state.message?.let { item { Text(it) } }
        item { Text("Recent samples", style = MaterialTheme.typography.titleMedium) }
        if (!state.loading && !state.storageError && state.sessionAvailable && state.samples.isEmpty()) item { Text("No locations saved yet.") }
        items(state.samples.take(20)) { sample -> Text("${sample.latitude}, ${sample.longitude}") }
        item { Text("Sync jobs", style = MaterialTheme.typography.titleMedium) }
        if (!state.loading && !state.storageError && state.sessionAvailable && state.jobs.isEmpty()) item { Text("No sync jobs yet.") }
        items(state.jobs.take(20), key = { it.id }) { job -> Text("${job.state.name.replace('_', ' ')} · attempt ${job.attempts}") }
    }
}
