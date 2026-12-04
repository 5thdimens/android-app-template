package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.Credentials
import com.example.architecture.security.AndroidSecretVault
import com.example.architecture.session.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the isolated instrumentation package; the installed app's data is never targeted. */
@RunWith(AndroidJUnit4::class)
class SessionCleanupIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val suffix = UUID.randomUUID().toString()
    private val markerDir = File(context.noBackupFilesDir, "cleanup-integration-$suffix")
    private val cacheDir = File(context.cacheDir, "cleanup-integration-$suffix")
    private val marker = AndroidCleanupMarker(markerDir)
    private val vault = AndroidSecretVault(context)
    private val credentials = VaultCredentialStore(vault, "cleanup-test-session")
    private val cache = BoundedFileCache(cacheDir, 1024, 5)
    private val wiper = SessionRecordWiper(context)

    @After fun removeFixtures() { markerDir.deleteRecursively(); cacheDir.deleteRecursively() }

    @Test fun clearsRealAdaptersAfterAdmittedWorkDrains() = runBlocking {
        val gate = SessionGate()
        val coordinator = SessionCleanupCoordinator(gate, marker, steps())
        assertTrue(coordinator.recover() is AppResult.Success)
        val dao = LocationDatabase.get(context).locations()
        val id = UUID.randomUUID().toString()
        dao.insertWithOutbox(LocationRow(id, 1.0, 2.0, 123))
        assertTrue(credentials.set(Credentials.newSession("test-access", "test-refresh")) is AppResult.Success)
        assertTrue(cache.put("synthetic", byteArrayOf(1, 2)) is AppResult.Success)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val active = async { gate.withPermit { entered.complete(Unit); release.await() } }
        entered.await()
        val cleanup = async { coordinator.clearSession() }
        withTimeout(5000) { gate.isOpen.first { !it } }
        assertTrue(gate.withPermit { Unit } is AppResult.Failure)
        assertTrue(dao.observeLocations().first().any { it.id == id })
        release.complete(Unit); active.await()
        assertTrue(cleanup.await() is AppResult.Success)
        assertTrue(dao.observeLocations().first().isEmpty())
        assertTrue(dao.observeOutbox().first().isEmpty())
        assertNull((credentials.read() as AppResult.Success).value)
        assertNull((cache.get("synthetic") as AppResult.Success).value)
        assertFalse((marker.pending() as AppResult.Success).value)
        assertTrue(gate.isOpen.value)
    }

    @Test fun recoversRealAdaptersAfterInterruptedCleanup() = runBlocking {
        val dao = LocationDatabase.get(context).locations()
        dao.insertWithOutbox(LocationRow(UUID.randomUUID().toString(), 3.0, 4.0, 124))
        assertTrue(credentials.set(Credentials.newSession("test-access", "test-refresh")) is AppResult.Success)
        assertTrue(cache.put("synthetic", byteArrayOf(3)) is AppResult.Success)
        val firstGate = SessionGate()
        val first = SessionCleanupCoordinator(firstGate, marker, steps(failCredentials = true))
        assertTrue(first.recover() is AppResult.Success)
        assertTrue(first.clearSession() is AppResult.Failure)
        assertTrue((marker.pending() as AppResult.Success).value)
        assertFalse(firstGate.isOpen.value)
        assertTrue(dao.observeLocations().first().isEmpty())
        assertNotNull((credentials.read() as AppResult.Success).value)
        val restartedGate = SessionGate()
        val restarted = SessionCleanupCoordinator(restartedGate, AndroidCleanupMarker(markerDir), steps())
        assertTrue(restarted.recover() is AppResult.Success)
        assertTrue(restartedGate.isOpen.value)
        assertFalse((marker.pending() as AppResult.Success).value)
        assertNull((credentials.read() as AppResult.Success).value)
        assertNull((cache.get("synthetic") as AppResult.Success).value)
    }

    private fun steps(failCredentials: Boolean = false) = object : CleanupSteps {
        // No real producer runs in this disposable test package.
        override suspend fun stopProducers(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun clearJobs(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun clearRecords(): AppResult<Unit> = wiper.clear()
        override suspend fun clearCredentials(): AppResult<Unit> = if (failCredentials) AppResult.Failure(AppError.System("TEST_INTERRUPTION")) else credentials.clear()
        override suspend fun clearCache(): AppResult<Unit> = cache.clear()
    }
}
