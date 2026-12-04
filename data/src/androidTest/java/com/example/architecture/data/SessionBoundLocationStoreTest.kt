package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionGate
import com.example.architecture.session.SessionRuntime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionBoundLocationStoreTest {
    @Test fun gateBlocksNewMutationsAndDrainsAdmittedWork() = runBlocking {
        val gate = SessionGate()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val sample = LocationSample(1.0, 2.0, 3)
        var writes = 0; var schedules = 0
        val repository = object : LocationRepository {
            override fun observeSamples(): Flow<List<LocationSample>> = flowOf(listOf(sample))
            override suspend fun record(sample: LocationSample): AppResult<Unit> { entered.complete(Unit); release.await(); writes++; return AppResult.Success(Unit) }
        }
        val scheduler = object : JobScheduler { override suspend fun scheduleSync(): AppResult<Unit> { schedules++; return AppResult.Success(Unit) } }
        val monitor = object : JobMonitor { override fun observeJobs(): Flow<List<JobSnapshot>> = flowOf(emptyList()) }
        val store = SessionBoundLocationStore(gate, repository, scheduler, monitor)
        assertTrue(store.record(sample) is AppResult.Failure)
        assertTrue(store.scheduleSync() is AppResult.Failure)
        assertNull(withTimeoutOrNull(100) { store.observeSamples().first() })
        gate.open()
        assertEquals(listOf(sample), store.observeSamples().first())
        val active = async { store.record(sample) }
        entered.await(); gate.close()
        assertTrue(store.record(sample) is AppResult.Failure)
        assertTrue(store.scheduleSync() is AppResult.Failure)
        val drained = async { gate.awaitDrained() }
        yield(); assertFalse(drained.isCompleted)
        release.complete(Unit)
        assertTrue(active.await() is AppResult.Success)
        drained.await()
        assertEquals(1, writes); assertEquals(0, schedules)
    }

    @Test fun workerRetriesWithoutOpeningDatabaseWhileGateIsClosed() = runBlocking {
        SessionRuntime.gate.close(); SessionRuntime.gate.awaitDrained()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
    }
}
