package com.example.architecture.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.architecture.config.OperationalConfigStore
import com.example.architecture.foundation.Clock
import com.example.architecture.foundation.DiagnosticsOwner
import com.example.architecture.jobs.JobHandlerRegistry
import com.example.architecture.session.SessionRuntime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** WorkManager supplies constraints; Room remains authoritative for attempts and outcomes. */
class DurableJobWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val raw = inputData.getString(DURABLE_JOB_ID) ?: return@withContext Result.failure()
        val id = try { UUID.fromString(raw) } catch (_: IllegalArgumentException) { return@withContext Result.failure() }
        if (id.toString() != raw) return@withContext Result.failure()
        if (!SessionRuntime.gate.isOpen.value) return@withContext Result.retry()
        try {
            val db = LocationDatabase.get(applicationContext)
            val config = OperationalConfigStore.get(applicationContext)
            val diagnostics = try { (applicationContext as? DiagnosticsOwner)?.diagnostics }
            catch (_: UninitializedPropertyAccessException) { null }
            // The sample backend exists only in debug; release has no configured handlers yet.
            val handlers = if (BuildConfig.DEBUG) syncJobRegistry(applicationContext, db.locations(),
                { config.flags.value.jobsEnabled }, { diagnostics?.log(it) }) else JobHandlerRegistry(emptyList())
            val dao = db.durableJobs()
            val executor = DurableJobExecutor(dao, handlers, Clock { System.currentTimeMillis() })
            when (DurableJobRunner(dao, executor, SessionRuntime.gate) { config.flags.value.jobsEnabled }.run(id.toString())) {
                DurableRunResult.FINISHED -> Result.success()
                DurableRunResult.RETRY -> Result.retry()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }
}
