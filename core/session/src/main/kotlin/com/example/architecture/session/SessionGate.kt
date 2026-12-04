package com.example.architecture.session

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Initially closed: startup recovery must complete before session work is admitted. */
class SessionGate {
    private val mutex = Mutex()
    private val mutableOpen = MutableStateFlow(false)
    val isOpen = mutableOpen.asStateFlow()
    private val mutableGeneration = MutableStateFlow(0L)
    val generation = mutableGeneration.asStateFlow()
    private var active = 0
    private var drained = CompletableDeferred<Unit>().apply { complete(Unit) }

    suspend fun <T> withPermit(action: suspend () -> T): AppResult<T> = withPermitForGeneration(null, action)

    /** Reject work that was initiated in an earlier session, including delayed callbacks. */
    suspend fun <T> withPermitForGeneration(expectedGeneration: Long?, action: suspend () -> T): AppResult<T> {
        val acquired = mutex.withLock {
            if (!mutableOpen.value || (expectedGeneration != null && mutableGeneration.value != expectedGeneration)) false else {
                if (active == 0) drained = CompletableDeferred()
                active++
                true
            }
        }
        if (!acquired) return AppResult.Failure(AppError.Business("SESSION_UNAVAILABLE"))
        return try { AppResult.Success(action()) }
        finally {
            withContext(NonCancellable) {
                mutex.withLock { active--; if (active == 0) drained.complete(Unit) }
            }
        }
    }
    suspend fun openGeneration(): Long? = mutex.withLock { if (mutableOpen.value) mutableGeneration.value else null }
    suspend fun currentGeneration(): Long = mutex.withLock { mutableGeneration.value }
    suspend fun close() = mutex.withLock { mutableOpen.value = false }
    suspend fun awaitDrained() {
        val pending = mutex.withLock { drained }
        pending.await()
    }
    suspend fun open() = mutex.withLock {
        check(active == 0) { "Cannot open while session work is still active" }
        if (!mutableOpen.value) mutableGeneration.value++
        mutableOpen.value = true
    }
}

/** Shared within the app's single process, including WorkManager workers. */
object SessionRuntime { val gate = SessionGate() }
