package com.example.architecture

import android.content.Context
import android.util.Log
import com.example.architecture.foundation.*
import com.example.architecture.telemetry.StructuredDiagnostics
import com.example.architecture.config.OperationalConfigStore
import com.example.architecture.data.AsyncDiagnosticSink
import com.example.architecture.data.EncryptedDiagnosticJournal
import com.example.architecture.data.BoundedFileCache
import com.example.architecture.data.LocationStore
import com.example.architecture.data.RoomDurableJobMonitor
import com.example.architecture.data.RoomDurableJobScheduler
import com.example.architecture.domain.DurableJobMonitor
import com.example.architecture.data.SessionBoundLocationStore
import com.example.architecture.session.SessionRuntime
import com.example.architecture.session.CleanupSteps
import com.example.architecture.session.SessionCleanupCoordinator
import com.example.architecture.data.AndroidCleanupMarker
import com.example.architecture.data.ThemeStore
import com.example.architecture.data.VaultCredentialStore
import com.example.architecture.network.CredentialStore
import com.example.architecture.location.AndroidLocationTracker
import com.example.architecture.security.AndroidSecretVault
import com.example.architecture.domain.*
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton fun diagnosticJournal(@ApplicationContext context: Context, vault: SecretVaultPort) =
        EncryptedDiagnosticJournal(java.io.File(context.noBackupFilesDir, "diagnostics"), vault)
    @Provides @Singleton fun diagnosticFileSink(journal: EncryptedDiagnosticJournal) = AsyncDiagnosticSink(journal)
    @Provides @Singleton fun diagnostics(fileSink: AsyncDiagnosticSink): Diagnostics = StructuredDiagnostics(
        Clock { System.currentTimeMillis() },
        listOf(fileSink) + if (BuildConfig.DEBUG) listOf(DiagnosticSink { Log.i("Architecture", it.toString()) }) else emptyList(),
    )
    @Provides @Singleton fun remoteConfigSource(): RemoteConfigSource = remoteConfigSourceForBuild()
    @Provides @Singleton fun operationalConfig(@ApplicationContext context: Context, remote: RemoteConfigSource): OperationalConfigPort = OperationalConfigStore.get(context, remote)
    @Provides @Singleton fun fileCache(@ApplicationContext context: Context): FileCachePort = BoundedFileCache(java.io.File(context.cacheDir, "blobs"), 16L * 1024 * 1024, 256)
    @Provides @Singleton fun locationStore(@ApplicationContext context: Context) = LocationStore(context)
    @Provides @Singleton fun sessionAvailability(): SessionAvailability = object : SessionAvailability { override val available = SessionRuntime.gate.isOpen; override val generation = SessionRuntime.gate.generation }
    @Provides @Singleton fun sessionBoundStore(store: LocationStore) = SessionBoundLocationStore(SessionRuntime.gate, store, store, store)
    @Provides fun locationRepository(store: SessionBoundLocationStore): LocationRepository = store
    @Provides fun jobScheduler(store: SessionBoundLocationStore): JobScheduler = store
    @Provides @Singleton fun cleanupSteps(@ApplicationContext context: Context, tracker: AndroidLocationTracker, vault: SecretVaultPort, cache: FileCachePort): CleanupSteps = AppCleanupSteps(context, tracker, vault, cache)
    @Provides @Singleton fun sessionCleanupCoordinator(@ApplicationContext context: Context, steps: CleanupSteps) = SessionCleanupCoordinator(SessionRuntime.gate, AndroidCleanupMarker(context.noBackupFilesDir), steps)
    @Provides @Singleton fun credentialStore(vault: SecretVaultPort): CredentialStore = VaultCredentialStore(vault)
    @Provides @Singleton fun secretVault(@ApplicationContext context: Context): SecretVaultPort = AndroidSecretVault(context)
    @Provides fun locationTracker(tracker: AndroidLocationTracker): LocationTrackerPort = tracker
    @Provides fun jobMonitor(store: SessionBoundLocationStore): JobMonitor = store
    @Provides @Singleton fun durableJobMonitor(@ApplicationContext context: Context): DurableJobMonitor = RoomDurableJobMonitor(context, SessionRuntime.gate)
    @Provides @Singleton fun durableJobScheduler(@ApplicationContext context: Context): DurableJobScheduler = RoomDurableJobScheduler(context, SessionRuntime.gate)
    @Provides @Singleton fun themeRepository(@ApplicationContext context: Context): ThemeRepository = ThemeStore(context)
}
