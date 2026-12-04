package com.example.architecture.config

import android.content.Context
import com.example.architecture.domain.OperationalConfigPort
import com.example.architecture.domain.OperationalFlags
import com.example.architecture.domain.RemoteConfigSource
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A missing remote provider leaves the last successfully stored settings in place. */
class OperationalConfigStore internal constructor(context: Context, remote: RemoteConfigSource) : OperationalConfigPort {
    @Volatile private var remote: RemoteConfigSource = remote
    private val preferences = context.applicationContext.getSharedPreferences("operational_config", Context.MODE_PRIVATE)
    private val refreshMutex = Mutex()
    private val mutableFlags = MutableStateFlow(readFlags())
    override val flags = mutableFlags.asStateFlow()
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> mutableFlags.value = readFlags() }

    init { preferences.registerOnSharedPreferenceChangeListener(listener) }

    private fun readFlags() = OperationalFlags(
        trackingEnabled = preferences.getBoolean("tracking_enabled", true),
        jobsEnabled = preferences.getBoolean("jobs_enabled", true),
    )

    override suspend fun refresh(): AppResult<Unit> = refreshMutex.withLock { try {
        val updated = remote.fetch()
        if (updated != null) withContext(Dispatchers.IO) {
            check(preferences.edit().putBoolean("tracking_enabled", updated.trackingEnabled)
                .putBoolean("jobs_enabled", updated.jobsEnabled).commit()) { "Could not persist operational settings" }
        }
        mutableFlags.value = readFlags()
        AppResult.Success(Unit)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { AppResult.Failure(AppError.System("CONFIG_REFRESH_FAILED", e)) } }

    companion object {
        @Volatile private var instance: OperationalConfigStore? = null
        fun get(context: Context, remote: RemoteConfigSource? = null): OperationalConfigStore = synchronized(this) {
            val store = instance ?: OperationalConfigStore(context, remote ?: RemoteConfigSource { null }).also { instance = it }
            if (remote != null) store.remote = remote
            store
        }
    }
}
