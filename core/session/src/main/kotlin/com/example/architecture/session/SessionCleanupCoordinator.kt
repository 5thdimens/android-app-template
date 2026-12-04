package com.example.architecture.session

import com.example.architecture.domain.SessionCleanupPort
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Marker methods must be durable and fail closed if their state is unreadable. */
interface CleanupMarker {
    suspend fun pending(): AppResult<Boolean>
    suspend fun begin(): AppResult<Unit>
    suspend fun finish(): AppResult<Unit>
}
/** Each step must be idempotent: recovery repeats every step after interruption. */
interface CleanupSteps {
    suspend fun stopProducers(): AppResult<Unit>
    /** Cancel again after admitted work drains, including anything it scheduled. */
    suspend fun clearJobs(): AppResult<Unit>
    suspend fun clearRecords(): AppResult<Unit>
    suspend fun clearCredentials(): AppResult<Unit>
    suspend fun clearCache(): AppResult<Unit>
}

class SessionCleanupCoordinator(
    private val gate: SessionGate,
    private val marker: CleanupMarker,
    private val steps: CleanupSteps,
) : SessionCleanupPort {
    /** Call before opening the gate or scheduling session work on every process start. */
    suspend fun recover(): AppResult<Unit> = operationMutex.withLock {
        guarded {
            gate.close()
            when (val pending = marker.pending()) {
                is AppResult.Failure -> pending
                is AppResult.Success -> if (pending.value) finishCleanup() else { gate.awaitDrained(); gate.open(); AppResult.Success(Unit) }
            }
        }
    }
    override suspend fun clearSession(): AppResult<Unit> {
        val generation = gate.openGeneration() ?: return AppResult.Failure(AppError.Business("SESSION_UNAVAILABLE"))
        return operationMutex.withLock {
            // A duplicate request queued during a completed cleanup must not wipe a new session.
            if (gate.currentGeneration() != generation) return@withLock AppResult.Success(Unit)
            guarded {
                gate.close()
                when (val started = marker.begin()) {
                    is AppResult.Failure -> started
                    is AppResult.Success -> finishCleanup()
                }
            }
        }
    }
    private suspend fun finishCleanup(): AppResult<Unit> {
        val stopped = steps.stopProducers()
        if (stopped is AppResult.Failure) return stopped
        gate.awaitDrained()
        for (step in listOf<suspend () -> AppResult<Unit>>(steps::clearJobs, steps::clearRecords, steps::clearCredentials, steps::clearCache)) {
            val result = step()
            if (result is AppResult.Failure) return result
        }
        val finished = marker.finish()
        if (finished is AppResult.Failure) return finished
        gate.open()
        return AppResult.Success(Unit)
    }
    private suspend fun guarded(action: suspend () -> AppResult<Unit>): AppResult<Unit> = try { action() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { AppResult.Failure(AppError.System("SESSION_CLEANUP_FAILED")) }
    private companion object { val operationMutex = Mutex() }
}
