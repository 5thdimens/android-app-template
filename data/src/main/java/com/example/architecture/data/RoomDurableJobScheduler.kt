package com.example.architecture.data

import android.content.Context
import androidx.work.WorkManager
import com.example.architecture.domain.DurableJobScheduler
import com.example.architecture.domain.JobDefinition
import com.example.architecture.domain.JobEnqueueResult
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.CancellationException

internal class DurableJobReconciler(private val dao: DurableJobDao, private val gate: SessionGate, private val work: DurableWorkAdmission) {
    suspend fun reconcile(): AppResult<Unit> {
        val admission = gate.withPermit {
            try {
                var failed = false
                for (id in dao.activeIds()) {
                    try { work.ensureScheduled(UUID.fromString(id)) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                }
                if (failed) AppResult.Failure(AppError.System("JOB_RECONCILE_FAILED")) else AppResult.Success(Unit)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppResult.Failure(AppError.System("JOB_RECONCILE_FAILED")) }
        }
        return when (admission) {
            is AppResult.Failure -> admission
            is AppResult.Success -> admission.value
        }
    }
}

class RoomDurableJobScheduler(context: Context, private val gate: SessionGate) : DurableJobScheduler {
    private val appContext = context.applicationContext
    private val clock = Clock { System.currentTimeMillis() }
    private suspend fun components(): Pair<DurableJobCoordinator, DurableJobReconciler> {
        val database = LocationDatabase.get(appContext)
        val work = WorkManagerDurableAdmission(database.durableJobs(), clock, DurableJobWorker::class.java, WorkManager.getInstance(appContext))
        return DurableJobCoordinator(DurableJobEnqueuer(database, gate, clock), gate, work) to DurableJobReconciler(database.durableJobs(), gate, work)
    }
    override suspend fun enqueue(definition: JobDefinition, sessionGeneration: Long): AppResult<JobEnqueueResult> = try {
        when (val admission = gate.withPermitForGeneration(sessionGeneration) { components().first.enqueue(definition, sessionGeneration) }) {
            is AppResult.Failure -> admission
            is AppResult.Success -> admission.value
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { AppResult.Failure(AppError.System("JOB_SCHEDULER_UNAVAILABLE")) }

    override suspend fun reconcile(): AppResult<Unit> = try {
        when (val admission = gate.withPermit { components().second.reconcile() }) {
            is AppResult.Failure -> admission
            is AppResult.Success -> admission.value
        }
    }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { AppResult.Failure(AppError.System("JOB_SCHEDULER_UNAVAILABLE")) }
}
