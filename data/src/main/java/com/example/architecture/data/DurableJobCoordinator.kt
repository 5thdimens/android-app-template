package com.example.architecture.data

import com.example.architecture.domain.JobDefinition
import com.example.architecture.domain.JobEnqueueResult
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** Ensure must be idempotent and return only after the operating system accepts the work. */
internal fun interface DurableWorkAdmission {
    suspend fun ensureScheduled(id: UUID)
}

/** Keeps session cleanup out of the persistence-to-scheduler handoff. */
internal class DurableJobCoordinator(
    private val enqueuer: DurableJobEnqueuer,
    private val gate: SessionGate,
    private val work: DurableWorkAdmission,
) {
    suspend fun enqueue(definition: JobDefinition, generation: Long): AppResult<JobEnqueueResult> {
        val admitted = gate.withPermitForGeneration(generation) {
            when (val saved = enqueuer.enqueue(definition, generation)) {
                is AppResult.Failure -> saved
                is AppResult.Success -> try {
                    // Even a duplicate needs scheduling: an earlier attempt may have died after commit.
                    work.ensureScheduled(saved.value.id)
                    saved
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { AppResult.Failure(AppError.System("JOB_SCHEDULE_FAILED")) }
            }
        }
        return when (admitted) {
            is AppResult.Failure -> admitted
            is AppResult.Success -> admitted.value
        }
    }
}
