package com.example.architecture

import com.example.architecture.location.AndroidLocationTracker
import com.example.architecture.session.CleanupSteps
import com.example.architecture.session.SessionCleanupCoordinator
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.domain.FileCachePort
import com.example.architecture.domain.LocationRepository
import com.example.architecture.domain.JobMonitor
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Debug-only access used by the isolated instrumentation fixture. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface FixtureTrackingEntryPoint {
    fun tracker(): AndroidLocationTracker
    fun cleanupSteps(): CleanupSteps
    fun cleanupCoordinator(): SessionCleanupCoordinator
    fun vault(): SecretVaultPort
    fun cache(): FileCachePort
    fun repository(): LocationRepository
    fun monitor(): JobMonitor
}
