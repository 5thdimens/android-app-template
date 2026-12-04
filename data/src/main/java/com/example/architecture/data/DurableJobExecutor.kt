package com.example.architecture.data

import com.example.architecture.foundation.Clock
import com.example.architecture.jobs.JobHandlerRegistry
import com.example.architecture.jobs.JobOutcome
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** Executes one eligible persisted job. The caller owns constraints, scheduling and recovery. */
internal class DurableJobExecutor(
    private val dao: DurableJobDao,
    private val handlers: JobHandlerRegistry,
    private val clock: Clock,
) {
    suspend fun execute(id: String): Boolean {
        val now = clock.nowMillis()
        require(now >= 0)
        val token = UUID.randomUUID().toString()
        if (dao.claim(id, token, now) != 1) return false
        val job = checkNotNull(dao.get(id))
        val outcome = try {
            handlers.execute(job.type, job.payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            JobOutcome.Retry
        }
        when (outcome) {
            JobOutcome.Complete -> dao.succeed(id, token)
            JobOutcome.Retry -> dao.retryOrDeadLetter(id, token, nextAttempt(job, maxOf(now, clock.nowMillis())), "HANDLER_RETRY")
            is JobOutcome.Failed -> dao.deadLetter(id, token, "HANDLER_FAILED")
        }
        return true
    }

    /** Only call after the scheduler has established that this exact attempt cannot still run. */
    suspend fun recoverInterrupted(id: String, expectedToken: String): Boolean {
        val job = dao.get(id) ?: return false
        if (job.state != "RUNNING" || job.runToken != expectedToken) return false
        val now = clock.nowMillis()
        require(now >= 0)
        return dao.retryOrDeadLetter(id, expectedToken, nextAttempt(job, now), "INTERRUPTED") == 1
    }
}

private fun nextAttempt(job: DurableJobRow, now: Long): Long {
    val multiplier = when (job.retryStrategy) {
        "LINEAR" -> job.attempts.toLong()
        "EXPONENTIAL_BACKOFF" -> 1L shl (job.attempts - 1).coerceIn(0, 30)
        else -> 0L
    }
    val delay = if (multiplier == 0L) 0L else
        minOf(18_000_000L, if (job.initialDelayMillis > 18_000_000L / multiplier) 18_000_000L else job.initialDelayMillis * multiplier)
    return if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
}
