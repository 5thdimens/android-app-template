package com.example.architecture.domain

import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class AppTheme { LIGHT, DARK, HIGH_CONTRAST }
interface ThemeRepository { val theme: Flow<AppTheme>; suspend fun setTheme(theme: AppTheme) }
class ObserveTheme(private val repository: ThemeRepository) { operator fun invoke(): Flow<AppTheme> = repository.theme }
class SetTheme(private val repository: ThemeRepository) { suspend operator fun invoke(theme: AppTheme) = repository.setTheme(theme) }

enum class SampleSource { MANUAL, TRACKING, DEMO }
data class LocationSample(val latitude: Double, val longitude: Double, val recordedAtMillis: Long, val source: SampleSource = SampleSource.MANUAL) {
    init { require(latitude.isFinite() && latitude in -90.0..90.0); require(longitude.isFinite() && longitude in -180.0..180.0) }
}
interface LocationRepository { fun observeSamples(): Flow<List<LocationSample>>; suspend fun record(sample: LocationSample): AppResult<Unit> }
class RecordLocation(private val repository: LocationRepository) { suspend operator fun invoke(sample: LocationSample) = repository.record(sample) }
enum class JobState { QUEUED, RUNNING, SUCCEEDED, RETRYING, FAILED, DEAD_LETTER }
data class JobSnapshot(val id: String, val state: JobState, val attempts: Int)
interface JobScheduler { suspend fun scheduleSync(): AppResult<Unit> }
interface JobMonitor { fun observeJobs(): Flow<List<JobSnapshot>> }

enum class TrackingMode { PASSIVE, BALANCED, HIGH_ACCURACY }
sealed interface TrackingStatus {
    data object Stopped : TrackingStatus
    data object Stopping : TrackingStatus
    data class Starting(val mode: TrackingMode) : TrackingStatus
    data class Active(val mode: TrackingMode, val batterySaver: Boolean) : TrackingStatus
    data class Failed(val reason: TrackingFailure) : TrackingStatus
}
enum class TrackingFailure { PERMISSION, LOCATION_DISABLED, START_FAILED, PROVIDER, STORAGE, DISABLED_BY_CONFIG, SESSION_UNAVAILABLE }
interface LocationTrackerPort {
    val status: Flow<TrackingStatus>
    fun start(mode: TrackingMode): AppResult<Unit>
    fun stop()
}

/** Secrets are returned only to the caller; implementations must fail closed on key loss. */
interface SecretVaultPort {
    suspend fun read(name: String): AppResult<ByteArray?>
    suspend fun write(name: String, value: ByteArray): AppResult<Unit>
    suspend fun remove(name: String): AppResult<Unit>
    suspend fun clear(): AppResult<Unit>
}

/** Locally cached operational controls; changes apply without an app restart. */
data class OperationalFlags(val trackingEnabled: Boolean = true, val jobsEnabled: Boolean = true)
interface OperationalConfigPort {
    val flags: StateFlow<OperationalFlags>
    suspend fun refresh(): AppResult<Unit>
}
fun interface RemoteConfigSource { suspend fun fetch(): OperationalFlags? }

/** Disposable app-private files; callers must not use this cache as authoritative storage. */
interface FileCachePort {
    suspend fun get(key: String): AppResult<ByteArray?>
    suspend fun put(key: String, value: ByteArray): AppResult<Unit>
    suspend fun remove(key: String): AppResult<Unit>
    suspend fun clear(): AppResult<Unit>
}

/** Cleanup stays unavailable until every persistent cleanup step has succeeded. */
interface SessionCleanupPort { suspend fun clearSession(): AppResult<Unit> }
class ClearSession(private val cleanup: SessionCleanupPort) { suspend operator fun invoke() = cleanup.clearSession() }

interface SessionAvailability { val available: StateFlow<Boolean>; val generation: StateFlow<Long> }
