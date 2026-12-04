package com.example.architecture.domain

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import com.example.architecture.foundation.AppResult

enum class JobNetwork { NONE, ANY, UNMETERED }
enum class JobUniqueness { KEEP_EXISTING, REPLACE, APPEND }
enum class JobRetryStrategy { NONE, LINEAR, EXPONENTIAL_BACKOFF }
data class JobConstraints(val network: JobNetwork = JobNetwork.NONE, val requiresCharging: Boolean = false, val requiresBatteryNotLow: Boolean = false)
data class JobRetryPolicy(val strategy: JobRetryStrategy = JobRetryStrategy.EXPONENTIAL_BACKOFF, val initialDelayMillis: Long = 30_000, val maxAttempts: Int = 5) {
    init {
        require(maxAttempts in 1..100)
        require(initialDelayMillis in (if (strategy == JobRetryStrategy.NONE) 0L else 10_000L)..18_000_000L)
    }
}

/** The caller supplies an idempotency ID and owns the serialized payload format. */
class JobDefinition(
    val id: UUID,
    val type: String,
    payload: ByteArray,
    val uniqueName: String? = null,
    val uniqueness: JobUniqueness = JobUniqueness.KEEP_EXISTING,
    val constraints: JobConstraints = JobConstraints(),
    val retry: JobRetryPolicy = JobRetryPolicy(),
) {
    private val payloadBytes = payload.also { require(it.size <= 10 * 1024) }.copyOf()
    init {
        require(type.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
        require(uniqueName == null || uniqueName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")))
    }
    fun payload(): ByteArray = payloadBytes.copyOf()
}
data class JobEnqueueResult(val id: UUID, val inserted: Boolean)

interface DurableJobScheduler {
    suspend fun enqueue(definition: JobDefinition, sessionGeneration: Long): AppResult<JobEnqueueResult>
    suspend fun reconcile(): AppResult<Unit>
}

enum class DurableJobState { QUEUED, RUNNING, RETRYING, SUCCEEDED, DEAD_LETTER, CANCELLED }
data class DurableJobSnapshot(
    val id: UUID,
    val type: String,
    val state: DurableJobState,
    val attempts: Int,
    val maxAttempts: Int,
    val enqueuedAtMillis: Long,
    val notBeforeMillis: Long,
    val lastErrorCode: String?,
)

/** Job history excludes serialized payloads. An unavailable session emits an empty list. */
fun interface DurableJobMonitor { fun observeJobs(): Flow<List<DurableJobSnapshot>> }
