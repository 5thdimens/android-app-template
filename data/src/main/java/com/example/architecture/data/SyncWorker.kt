package com.example.architecture.data

import android.content.Context
import com.example.architecture.config.OperationalConfigStore
import com.example.architecture.session.SessionRuntime
import com.example.architecture.jobs.JobHandler
import com.example.architecture.jobs.JobHandlerRegistration
import com.example.architecture.jobs.JobHandlerRegistry
import com.example.architecture.jobs.JobOutcome
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.DiagnosticEvent
import com.example.architecture.foundation.DiagnosticType
import com.example.architecture.foundation.DiagnosticReason
import com.example.architecture.foundation.DiagnosticsOwner
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        when (val result = SessionRuntime.gate.withPermit { runSync() }) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> Result.retry()
        }
    }
    private suspend fun runSync(): Result {
        // The loopback service is deliberately available only in debug builds.
        if (!BuildConfig.DEBUG) return Result.failure()
        val diagnostics = try { (applicationContext as? DiagnosticsOwner)?.diagnostics }
        catch (_: UninitializedPropertyAccessException) { null }
        val config = OperationalConfigStore.get(applicationContext)
        if (!config.flags.value.jobsEnabled) return Result.success()
        val dao = try { LocationDatabase.get(applicationContext).locations() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { diagnostics?.log(DiagnosticEvent(DiagnosticType.SYNC_STORAGE_FAILED)); return Result.failure() }
        val registry = syncJobRegistry(applicationContext, dao, { config.flags.value.jobsEnabled }, { diagnostics?.log(it) })
        // Older scheduled requests contain no type; they remain valid after upgrade.
        val type = if (inputData.keyValueMap.containsKey(JOB_TYPE_KEY)) inputData.getString(JOB_TYPE_KEY) ?: return Result.failure() else SYNC_LOCATIONS
        return when (registry.execute(type)) {
            JobOutcome.Complete -> Result.success()
            JobOutcome.Retry -> Result.retry()
            is JobOutcome.Failed -> Result.failure()
        }
    }
}

/** Shared by both workers so that a record cannot be uploaded concurrently by two paths. */
internal fun syncJobRegistry(context: Context, dao: LocationDao, enabled: () -> Boolean, onDeadLetter: (DiagnosticEvent) -> Unit): JobHandlerRegistry {
    val uploader = createSyncUploader(context)
    val processor = SyncProcessor(dao, enabled, onDeadLetter, uploader::upload)
    return JobHandlerRegistry(listOf(JobHandlerRegistration(SYNC_LOCATIONS, JobHandler { payload ->
        when {
            payload.isNotEmpty() -> JobOutcome.Failed(AppError.Business("INVALID_SYNC_PAYLOAD"))
            syncLock.withLock { processor.run() } -> JobOutcome.Retry
            else -> JobOutcome.Complete
        }
    })))
}

private val syncLock = Mutex()

/** Returns true if at least one record needs another WorkManager attempt. */
internal class SyncProcessor(
    private val dao: LocationDao,
    private val isEnabled: () -> Boolean = { true },
    private val onDeadLetter: (DiagnosticEvent) -> Unit = {},
    private val upload: suspend (LocationRow) -> Int,
) {
    suspend fun run(): Boolean {
        var needsRetry = false
        for (item in dao.pending()) {
            if (!isEnabled()) return false
            val row = item.location
            // A process can die after recording RUNNING, so enforce the limit on recovery too.
            if (item.outbox.attempts >= MAX_ATTEMPTS) {
                deadLetter(row.id, item.outbox.attempts, DiagnosticReason.ATTEMPTS_EXHAUSTED)
                continue
            }
            val attempt = item.outbox.attempts + 1
            dao.update(row.id, "RUNNING", attempt)
            val status = try { upload(row) } catch (_: java.io.IOException) { null }
            when {
                status != null && status in 200..299 -> dao.update(row.id, "SUCCEEDED", attempt)
                status != null && status in 400..499 && status != 408 && status != 429 ->
                    deadLetter(row.id, attempt, DiagnosticReason.NON_RETRYABLE)
                attempt >= MAX_ATTEMPTS -> deadLetter(row.id, attempt, DiagnosticReason.ATTEMPTS_EXHAUSTED)
                else -> { dao.update(row.id, "RETRYING", attempt); needsRetry = true }
            }
        }
        return needsRetry
    }

    private suspend fun deadLetter(id: String, attempt: Int, reason: DiagnosticReason) {
        dao.update(id, "DEAD_LETTER", attempt)
        try { onDeadLetter(DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, reason, attempt)) }
        catch (_: RuntimeException) { /* Keep the persisted job state if diagnostics fails. */ }
    }

    private companion object { const val MAX_ATTEMPTS = 5 }
}


internal const val JOB_TYPE_KEY = "job_type"
internal const val SYNC_LOCATIONS = "SYNC_LOCATIONS"

internal fun interface SyncUploader { suspend fun upload(row: LocationRow): Int }
