package com.example.architecture.data

import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionGate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class DurableRunResult { FINISHED, RETRY }

/** All durable attempts in this single-process app must enter through this shared lock. */
internal class DurableJobRunner(
    private val dao: DurableJobDao,
    private val executor: DurableJobExecutor,
    private val gate: SessionGate,
    private val enabled: () -> Boolean,
) {
    suspend fun run(id: String): DurableRunResult = lock.withLock {
        when (val admission = gate.withPermit { runAdmitted(id) }) {
            is AppResult.Failure -> DurableRunResult.RETRY
            is AppResult.Success -> admission.value
        }
    }

    private suspend fun runAdmitted(id: String): DurableRunResult {
        if (!enabled()) return DurableRunResult.RETRY
        val row = dao.get(id) ?: return DurableRunResult.FINISHED
        when (row.state) {
            "SUCCEEDED", "DEAD_LETTER", "CANCELLED" -> return DurableRunResult.FINISHED
            "RUNNING" -> {
                // The lock guarantees that an earlier in-process attempt has exited.
                val token = checkNotNull(row.runToken)
                executor.recoverInterrupted(id, token)
            }
            "QUEUED", "RETRYING" -> executor.execute(id)
            else -> error("Unknown durable job state")
        }
        return when (dao.get(id)?.state) {
            null, "SUCCEEDED", "DEAD_LETTER", "CANCELLED" -> DurableRunResult.FINISHED
            "QUEUED", "RUNNING", "RETRYING" -> DurableRunResult.RETRY
            else -> error("Unknown durable job state")
        }
    }

    private companion object { val lock = Mutex() }
}
