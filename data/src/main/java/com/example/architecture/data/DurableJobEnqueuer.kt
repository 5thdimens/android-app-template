package com.example.architecture.data

import androidx.room.withTransaction
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** Persists a validated definition; OS scheduling is a separate, not-yet-wired step. */
internal class DurableJobEnqueuer(private val database: LocationDatabase, private val gate: SessionGate, private val clock: Clock) {
    suspend fun enqueue(definition: JobDefinition, sessionGeneration: Long): AppResult<JobEnqueueResult> {
        val admission = gate.withPermitForGeneration(sessionGeneration) {
            try {
                database.withTransaction {
                    val dao = database.durableJobs()
                    val id = definition.id.toString()
                    val existingId = dao.get(id)
                    if (existingId != null) {
                        return@withTransaction if (existingId.matches(definition)) AppResult.Success(JobEnqueueResult(definition.id, false))
                        else AppResult.Failure(AppError.Business("JOB_ID_CONFLICT"))
                    }
                    val now = clock.nowMillis()
                    if (now < 0) return@withTransaction AppResult.Failure(AppError.System("INVALID_CLOCK"))
                    val active = definition.uniqueName?.let { dao.activeByName(it) }.orEmpty()
                    var predecessor: String? = null
                    when (definition.uniqueness) {
                        JobUniqueness.KEEP_EXISTING -> if (active.isNotEmpty()) return@withTransaction AppResult.Success(JobEnqueueResult(UUID.fromString(active.first().id), false))
                        JobUniqueness.REPLACE -> {
                            if (active.any { it.state == "RUNNING" }) return@withTransaction AppResult.Failure(AppError.Business("JOB_ALREADY_RUNNING"))
                            definition.uniqueName?.let { dao.cancelPendingByName(it) }
                        }
                        JobUniqueness.APPEND -> if (active.isNotEmpty()) {
                            val byId = active.associateBy { it.id }
                            val parents = active.mapNotNull { it.predecessorId }.toSet()
                            val tail = active.singleOrNull { it.id !in parents }
                                ?: return@withTransaction AppResult.Failure(AppError.System("JOB_CHAIN_INCONSISTENT"))
                            val visited = mutableSetOf<String>()
                            var current: DurableJobRow? = tail
                            while (current != null && visited.add(current.id)) current = byId[current.predecessorId]
                            if (current != null || visited.size != active.size) return@withTransaction AppResult.Failure(AppError.System("JOB_CHAIN_INCONSISTENT"))
                            predecessor = tail.id
                        }
                    }
                    dao.insert(DurableJobRow(id, definition.type, definition.payload(), definition.uniqueName, definition.uniqueness.name,
                        definition.constraints.network.name, definition.constraints.requiresCharging, definition.constraints.requiresBatteryNotLow,
                        definition.retry.strategy.name, definition.retry.initialDelayMillis, definition.retry.maxAttempts,
                        "QUEUED", 0, now, now, null, null, predecessor))
                    AppResult.Success(JobEnqueueResult(definition.id, true))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppResult.Failure(AppError.System("JOB_ENQUEUE_FAILED")) }
        }
        return when (admission) {
            is AppResult.Failure -> admission
            is AppResult.Success -> admission.value
        }
    }
}

private fun DurableJobRow.matches(definition: JobDefinition): Boolean =
    type == definition.type && payload.contentEquals(definition.payload()) && uniqueName == definition.uniqueName &&
        uniquenessPolicy == definition.uniqueness.name && network == definition.constraints.network.name &&
        requiresCharging == definition.constraints.requiresCharging && requiresBatteryNotLow == definition.constraints.requiresBatteryNotLow &&
        retryStrategy == definition.retry.strategy.name && initialDelayMillis == definition.retry.initialDelayMillis && maxAttempts == definition.retry.maxAttempts
