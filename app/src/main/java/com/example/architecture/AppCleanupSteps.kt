package com.example.architecture

import android.content.Context
import androidx.work.WorkManager
import com.example.architecture.data.SessionRecordWiper
import com.example.architecture.data.VaultCredentialStore
import com.example.architecture.data.DURABLE_JOB_TAG
import com.example.architecture.domain.FileCachePort
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.location.AndroidLocationTracker
import com.example.architecture.session.CleanupSteps
import com.example.architecture.session.SessionRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Only called by the cleanup coordinator after it has closed the session gate. */
class AppCleanupSteps(
    private val context: Context,
    private val tracker: AndroidLocationTracker,
    private val vault: SecretVaultPort,
    private val cache: FileCachePort,
) : CleanupSteps {
    override suspend fun stopProducers(): AppResult<Unit> {
        if (SessionRuntime.gate.isOpen.value) return unavailable()
        val stopped = tracker.stopForCleanup()
        if (stopped is AppResult.Failure) return stopped
        return cancelJobs()
    }
    override suspend fun clearJobs(): AppResult<Unit> = cancelJobs()
    private suspend fun cancelJobs(): AppResult<Unit> = withContext(Dispatchers.IO) {
        if (SessionRuntime.gate.isOpen.value) return@withContext unavailable()
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                val manager = WorkManager.getInstance(context)
                manager.cancelUniqueWork("sync-locations").result.get()
                manager.cancelAllWorkByTag(DURABLE_JOB_TAG).result.get()
            }
            AppResult.Success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppResult.Failure(AppError.System("SESSION_JOBS_CLEAR_FAILED")) }
    }
    override suspend fun clearRecords(): AppResult<Unit> = ifClosed { SessionRecordWiper(context).clear() }
    override suspend fun clearCredentials(): AppResult<Unit> = ifClosed {
        val result = VaultCredentialStore(vault).clear()
        if (result is AppResult.Failure) result else VaultCredentialStore(vault, "debug-sync-session").clear()
    }
    override suspend fun clearCache(): AppResult<Unit> = ifClosed { cache.clear() }
    private suspend fun ifClosed(action: suspend () -> AppResult<Unit>): AppResult<Unit> =
        if (SessionRuntime.gate.isOpen.value) unavailable() else action()
    private fun unavailable(): AppResult<Unit> = AppResult.Failure(AppError.Business("SESSION_STILL_OPEN"))
}
