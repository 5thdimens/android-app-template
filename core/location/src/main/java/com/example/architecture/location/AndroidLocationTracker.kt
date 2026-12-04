package com.example.architecture.location

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class AndroidLocationTracker @Inject constructor(@param:ApplicationContext private val context: Context, private val config: OperationalConfigPort, private val session: SessionAvailability) : LocationTrackerPort {
    private val mutableStatus = MutableStateFlow<TrackingStatus>(TrackingStatus.Stopped)
    override val status = mutableStatus.asStateFlow()
    internal fun update(status: TrackingStatus) { mutableStatus.value = status }
    private enum class ServiceState { STOPPED, CREATED, FOREGROUND }
    private val serviceState = MutableStateFlow(ServiceState.STOPPED)
    internal fun serviceCreated() { serviceState.value = ServiceState.CREATED }
    internal fun serviceForeground() { serviceState.value = ServiceState.FOREGROUND }
    internal fun serviceDestroyed() { serviceState.value = ServiceState.STOPPED }
    internal fun currentGeneration(): Long = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getLong(GENERATION, 0L)
    internal fun persistActiveIfAllowed(mode: TrackingMode, expectedGeneration: Long): Boolean = synchronized(trackingLock) {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (!session.available.value || prefs.getLong(GENERATION, 0L) != expectedGeneration) false
        else { prefs.edit().putBoolean(ACTIVE, true).putString(EXTRA_MODE, mode.name).apply(); true }
    }
    /** Caller must close the session gate before invoking this method. */
    suspend fun stopForCleanup(): AppResult<Unit> = withContext(Dispatchers.IO) {
        try {
            if (session.available.value) return@withContext AppResult.Failure(AppError.Business("SESSION_STILL_OPEN"))
            synchronized(trackingLock) {
                val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                val generation = prefs.getLong(GENERATION, 0L)
                check(generation != Long.MAX_VALUE)
                check(prefs.edit().putBoolean(ACTIVE, false).putLong(GENERATION, generation + 1).commit())
            }
            // Stopping a service before it handles startForegroundService can crash
            // the process. A queued start has the old generation and rejects itself.
            val waitForDestruction = withContext(Dispatchers.Main) {
                when (serviceState.value) {
                    ServiceState.FOREGROUND -> {
                        context.stopService(Intent(context, LocationTrackingService::class.java))
                        true
                    }
                    ServiceState.CREATED -> true
                    ServiceState.STOPPED -> false
                }
            }
            if (waitForDestruction) check(withTimeoutOrNull(10_000) { serviceState.first { it == ServiceState.STOPPED }; true } == true)
            update(TrackingStatus.Stopped)
            AppResult.Success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppResult.Failure(AppError.System("TRACKING_STOP_FAILED")) }
    }
    override fun start(mode: TrackingMode): AppResult<Unit> = synchronized(trackingLock) {
        if (!session.available.value) {
            update(TrackingStatus.Failed(TrackingFailure.SESSION_UNAVAILABLE))
            return@synchronized AppResult.Failure(AppError.Business("SESSION_UNAVAILABLE"))
        }
        if (!config.flags.value.trackingEnabled) {
            update(TrackingStatus.Failed(TrackingFailure.DISABLED_BY_CONFIG))
            return@synchronized AppResult.Failure(AppError.Business("TRACKING_DISABLED"))
        }
        try {
            update(TrackingStatus.Starting(mode))
            val intent = Intent(context, LocationTrackingService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_MODE, mode.name).putExtra(EXTRA_GENERATION, currentGeneration())
            ContextCompat.startForegroundService(context, intent)
            AppResult.Success(Unit)
        } catch (e: RuntimeException) {
            update(TrackingStatus.Failed(TrackingFailure.START_FAILED))
            AppResult.Failure(AppError.System("TRACKING_START_FAILED", e))
        }
    }
    override fun stop() {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(ACTIVE, false).apply()
        if (mutableStatus.value is TrackingStatus.Stopped || mutableStatus.value is TrackingStatus.Failed) {
            update(TrackingStatus.Stopped)
            return
        }
        update(TrackingStatus.Stopping)
        try {
            context.startService(Intent(context, LocationTrackingService::class.java).setAction(ACTION_STOP))
        } catch (_: RuntimeException) {
            context.stopService(Intent(context, LocationTrackingService::class.java))
            update(TrackingStatus.Stopped)
        }
    }
    companion object {
        internal const val ACTION_START = "com.example.architecture.location.START"
        internal const val ACTION_STOP = "com.example.architecture.location.STOP"
        internal const val EXTRA_MODE = "mode"
        internal const val EXTRA_GENERATION = "tracking-generation"
        internal const val GENERATION = "generation"
        private val trackingLock = Any()
        internal const val PREFERENCES = "tracking_state"
        internal const val ACTIVE = "active"
    }
}
