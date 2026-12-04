package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.workDataOf
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.Credentials
import com.example.architecture.security.AndroidSecretVault
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Before
import org.junit.After
import com.example.architecture.session.SessionRuntime
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SyncWorkerTest {
    @Before fun openGate() = runBlocking { SessionRuntime.gate.open() }
    @After fun closeGate() = runBlocking { SessionRuntime.gate.close(); SessionRuntime.gate.awaitDrained() }
    @Test fun unknownOrMalformedJobTypeCannotConsumeOutbox() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated data test package", context.packageName == "com.example.architecture.data.test")
        val database = LocationDatabase.get(context)
        val dao = database.locations()
        val id = UUID.randomUUID().toString()
        try {
            dao.insertWithOutbox(LocationRow(id, 1.0, 2.0, 123L))
            val unknown = TestListenableWorkerBuilder<SyncWorker>(context)
                .setInputData(workDataOf(JOB_TYPE_KEY to "UNKNOWN_JOB")).build()
            assertEquals(ListenableWorker.Result.failure(), unknown.doWork())
            val malformed = TestListenableWorkerBuilder<SyncWorker>(context)
                .setInputData(workDataOf(JOB_TYPE_KEY to 42)).build()
            assertEquals(ListenableWorker.Result.failure(), malformed.doWork())
            val job = dao.observeOutbox().first().single { it.locationId == id }
            assertEquals("QUEUED", job.state)
            assertEquals(0, job.attempts)
        } finally {
            database.openHelper.writableDatabase.execSQL("DELETE FROM locations WHERE id = ?", arrayOf(id))
        }
    }

    @Test fun sendsPendingRecordToLocalTestService() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("syncServer") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = VaultCredentialStore(AndroidSecretVault(context), "debug-sync-session")
        assertTrue(credentials.clear() is AppResult.Success)
        val dao = LocationDatabase.get(context).locations()
        val id = UUID.randomUUID().toString()
        try {
            dao.insertWithOutbox(LocationRow(id, 51.5074, -0.1278, 123L))
            val worker = TestListenableWorkerBuilder<SyncWorker>(context)
                .setInputData(workDataOf(JOB_TYPE_KEY to SYNC_LOCATIONS)).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals("SUCCEEDED", dao.observeOutbox().first().single { it.locationId == id }.state)
            val active = (credentials.read() as AppResult.Success).value!!
            assertFalse(active.refreshPending)
            assertNotEquals("expired-test-access", active.accessToken)
            // Simulate process death after the server commits but before local success is recorded.
            dao.update(id, "RUNNING", 1)
            val restarted = TestListenableWorkerBuilder<SyncWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), restarted.doWork())
            val job = dao.observeOutbox().first().single { it.locationId == id }
            assertEquals("SUCCEEDED", job.state)
            assertEquals(2, job.attempts)
        } finally { credentials.clear() }
    }

    @Test fun recoversInterruptedSyntheticRefresh() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("syncServer") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = VaultCredentialStore(AndroidSecretVault(context), "debug-sync-session")
        assertTrue(credentials.clear() is AppResult.Success)
        val stale = Credentials.newSession("expired-test-access", "unknown-test-refresh")
        assertTrue(credentials.set(stale) is AppResult.Success)
        assertEquals(true, (credentials.replaceIfCurrent(stale, stale.copy(refreshPending = true)) as AppResult.Success).value)
        val dao = LocationDatabase.get(context).locations()
        val id = UUID.randomUUID().toString()
        try {
            dao.insertWithOutbox(LocationRow(id, 40.0, -3.0, 124L))
            val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals("SUCCEEDED", dao.observeOutbox().first().single { it.locationId == id }.state)
            val active = (credentials.read() as AppResult.Success).value!!
            assertFalse(active.refreshPending)
            assertNotEquals(stale.session, active.session)
        } finally { credentials.clear() }
    }
    @Test fun savesAndRetainsOfflineRecord() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlinePhase") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = VaultCredentialStore(AndroidSecretVault(context), "debug-sync-session")
        assertTrue(credentials.clear() is AppResult.Success)
        val dao = LocationDatabase.get(context).locations()
        dao.insertWithOutbox(LocationRow(OFFLINE_ID, 12.0, 34.0, 125L))
        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals("RETRYING", dao.observeOutbox().first().single { it.locationId == OFFLINE_ID }.state)
        assertTrue(dao.observeLocations().first().any { it.id == OFFLINE_ID })
    }

    @Test fun syncsOfflineRecordAfterProcessRestart() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("onlinePhase") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = VaultCredentialStore(AndroidSecretVault(context), "debug-sync-session")
        try {
            val dao = LocationDatabase.get(context).locations()
            assertEquals("RETRYING", dao.observeOutbox().first().single { it.locationId == OFFLINE_ID }.state)
            assertTrue(dao.observeLocations().first().any { it.id == OFFLINE_ID })
            val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            val job = dao.observeOutbox().first().single { it.locationId == OFFLINE_ID }
            assertEquals("SUCCEEDED", job.state)
            assertEquals(2, job.attempts)
        } finally { credentials.clear() }
    }

    companion object { private const val OFFLINE_ID = "00000000-0000-4000-8000-000000000123" }

}
