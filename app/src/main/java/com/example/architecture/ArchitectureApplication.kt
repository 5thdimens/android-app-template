package com.example.architecture

import android.app.Application
import com.example.architecture.domain.JobScheduler
import com.example.architecture.domain.DurableJobRepair
import com.example.architecture.domain.DurableJobScheduler
import com.example.architecture.session.SessionCleanupCoordinator
import com.example.architecture.session.SessionRuntime
import kotlinx.coroutines.flow.combine
import com.example.architecture.domain.OperationalConfigPort
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.DiagnosticEvent
import com.example.architecture.foundation.DiagnosticType
import com.example.architecture.foundation.Diagnostics
import com.example.architecture.foundation.DiagnosticsOwner
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@HiltAndroidApp
class ArchitectureApplication : Application(), DiagnosticsOwner {
    @Inject override lateinit var diagnostics: Diagnostics
    @Inject lateinit var scheduler: JobScheduler
    @Inject lateinit var durableScheduler: DurableJobScheduler
    @Inject lateinit var config: OperationalConfigPort
    @Inject lateinit var sessionCleanup: SessionCleanupCoordinator
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onCreate() {
        super.onCreate()
        applicationScope.launch {
            var previousFailed = false
            while (isActive) {
                val failed = config.refresh() is AppResult.Failure
                if (failed && !previousFailed) diagnostics.log(DiagnosticEvent(DiagnosticType.CONFIG_REFRESH_FAILED))
                previousFailed = failed
                delay(30_000)
            }
        }
        applicationScope.launch {
            if (sessionCleanup.recover() is AppResult.Failure) diagnostics.log(DiagnosticEvent(DiagnosticType.SESSION_RECOVERY_FAILED))
        }
        applicationScope.launch {
            combine(config.flags.map { it.jobsEnabled }, SessionRuntime.gate.isOpen) { enabled, open -> enabled && open }.distinctUntilChanged().collect { enabled ->
                if (enabled && scheduler.scheduleSync() is AppResult.Failure) diagnostics.log(DiagnosticEvent(DiagnosticType.SYNC_SCHEDULE_FAILED))
            }
        }
        applicationScope.launch {
            val active = combine(config.flags.map { it.jobsEnabled }, SessionRuntime.gate.isOpen) { enabled, open -> enabled && open }.distinctUntilChanged()
            DurableJobRepair(durableScheduler).run(active) {
                diagnostics.log(DiagnosticEvent(DiagnosticType.SYNC_SCHEDULE_FAILED))
            }
        }
    }
}
