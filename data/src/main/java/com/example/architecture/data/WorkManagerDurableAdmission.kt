package com.example.architecture.data

import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.architecture.foundation.Clock
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal const val DURABLE_JOB_ID = "durable_job_id"
const val DURABLE_JOB_TAG = "session-durable-jobs"
internal fun durableWorkName(id: UUID) = "durable-job:$id"

/** Only the ID enters WorkManager; payloads remain in encrypted Room storage. */
internal class WorkManagerDurableAdmission internal constructor(
    private val dao: DurableJobDao,
    private val clock: Clock,
    private val workerClass: Class<out ListenableWorker>,
    private val submit: suspend (String, OneTimeWorkRequest) -> Unit,
) : DurableWorkAdmission {
    constructor(dao: DurableJobDao, clock: Clock, workerClass: Class<out ListenableWorker>, workManager: WorkManager) :
        this(dao, clock, workerClass, { name, request ->
            // Cleanup must not overtake a WorkManager operation that is still being committed.
            withContext(NonCancellable + Dispatchers.IO) {
                workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
            }
        })

    override suspend fun ensureScheduled(id: UUID) {
        val job = checkNotNull(dao.get(id.toString())) { "Missing durable job" }
        when (job.state) {
            "SUCCEEDED", "DEAD_LETTER", "CANCELLED" -> return
            "QUEUED", "RETRYING", "RUNNING" -> Unit
            else -> error("Unknown durable job state")
        }
        val now = clock.nowMillis()
        require(now >= 0 && job.notBeforeMillis >= 0)
        val network = when (job.network) {
            "NONE" -> NetworkType.NOT_REQUIRED
            "ANY" -> NetworkType.CONNECTED
            "UNMETERED" -> NetworkType.UNMETERED
            else -> error("Unknown network constraint")
        }
        val constraints = Constraints.Builder().setRequiredNetworkType(network)
            .setRequiresCharging(job.requiresCharging).setRequiresBatteryNotLow(job.requiresBatteryNotLow).build()
        val delay = if (job.notBeforeMillis > now) job.notBeforeMillis - now else 0L
        val request = OneTimeWorkRequest.Builder(workerClass)
            .setInputData(workDataOf(DURABLE_JOB_ID to id.toString()))
            .setConstraints(constraints)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .addTag(DURABLE_JOB_TAG)
            .build()
        submit(durableWorkName(id), request)
    }
}
