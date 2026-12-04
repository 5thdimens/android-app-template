package com.example.architecture

import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionCleanupCoordinator
import com.example.architecture.session.SessionRuntime
import com.example.architecture.settings.CleanupStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Keeps cleanup running when the settings screen is left or recreated. */
@Singleton
class SessionCleanupController @Inject constructor(private val coordinator: SessionCleanupCoordinator) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStatus = MutableStateFlow(CleanupStatus.IDLE)
    val status = mutableStatus.asStateFlow()

    fun clear() = start(CleanupStatus.CLEARED, CleanupStatus.CLEAR_FAILED) { coordinator.clearSession() }
    fun retryRecovery() = start(CleanupStatus.RECOVERED, CleanupStatus.RECOVERY_FAILED) {
        if (SessionRuntime.gate.isOpen.value) AppResult.Success(Unit) else coordinator.recover()
    }
    private fun start(success: CleanupStatus, failure: CleanupStatus, action: suspend () -> AppResult<Unit>) {
        synchronized(this) {
            if (mutableStatus.value == CleanupStatus.WORKING) return
            mutableStatus.value = CleanupStatus.WORKING
            scope.launch {
                mutableStatus.value = try { if (action() is AppResult.Success) success else failure }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { failure }
            }
        }
    }
}
