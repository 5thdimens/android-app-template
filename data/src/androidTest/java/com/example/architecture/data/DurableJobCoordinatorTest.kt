package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.JobDefinition
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobCoordinatorTest {
    @Test fun failedHandoffLeavesJobAndDuplicateRetrySchedulesIt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            var calls = 0
            val coordinator = DurableJobCoordinator(DurableJobEnqueuer(db, gate, Clock { 100 }), gate, DurableWorkAdmission {
                calls++
                if (calls == 1) throw IOException()
            })
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(1))
            assertEquals(AppResult.Failure(AppError.System("JOB_SCHEDULE_FAILED")), coordinator.enqueue(job, generation))
            assertEquals("QUEUED", db.durableJobs().get(job.id.toString())!!.state)
            val retry = coordinator.enqueue(job, generation) as AppResult.Success
            assertEquals(job.id, retry.value.id)
            assertFalse(retry.value.inserted)
            assertEquals(2, calls)
            assertEquals(1, db.durableJobs().observeAll().first().size)
            gate.close(); gate.awaitDrained(); gate.open()
            assertTrue(coordinator.enqueue(job, generation) is AppResult.Failure)
            assertEquals(2, calls)
        } finally { db.close() }
    }

    @Test fun sessionDrainWaitsForSchedulingHandoff() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val coordinator = DurableJobCoordinator(DurableJobEnqueuer(db, gate, Clock { 100 }), gate, DurableWorkAdmission {
                entered.complete(Unit)
                release.await()
            })
            val operation = async { coordinator.enqueue(JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf()), generation) }
            entered.await()
            gate.close()
            val drained = async { gate.awaitDrained() }
            kotlinx.coroutines.yield()
            assertFalse(drained.isCompleted)
            release.complete(Unit)
            assertTrue(operation.await() is AppResult.Success)
            drained.await()
        } finally { db.close() }
    }
}
