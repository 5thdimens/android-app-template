package com.example.architecture.data

import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionGate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emptyFlow

/** Admits mutations only while the shared session gate is open. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionBoundLocationStore(
    private val gate: SessionGate,
    private val repository: LocationRepository,
    private val scheduler: JobScheduler,
    private val monitor: JobMonitor,
) : LocationRepository, JobScheduler, JobMonitor {
    override fun observeSamples() = gate.isOpen.flatMapLatest { if (it) repository.observeSamples() else emptyFlow() }
    override fun observeJobs() = gate.isOpen.flatMapLatest { if (it) monitor.observeJobs() else emptyFlow() }
    override suspend fun record(sample: LocationSample): AppResult<Unit> = when (val result = gate.withPermit { repository.record(sample) }) {
        is AppResult.Failure -> result
        is AppResult.Success -> result.value
    }
    override suspend fun scheduleSync(): AppResult<Unit> = when (val result = gate.withPermit { scheduler.scheduleSync() }) {
        is AppResult.Failure -> result
        is AppResult.Success -> result.value
    }
}
