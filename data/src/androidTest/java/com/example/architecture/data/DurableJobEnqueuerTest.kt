package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobEnqueuerTest {
    private fun definition(id: UUID = UUID.randomUUID(), policy: JobUniqueness = JobUniqueness.KEEP_EXISTING, payload: ByteArray = byteArrayOf(1)) =
        JobDefinition(id, "SAMPLE", payload, "shared", policy)

    @Test fun concurrentKeepAndIdempotentRetryPersistOnlyOneJob() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            val inputs = List(8) { definition() }
            val results = inputs.map { job -> async(Dispatchers.IO) { enqueuer.enqueue(job, generation) } }.awaitAll()
            assertTrue(results.all { it is AppResult.Success })
            val values = results.map { (it as AppResult.Success).value }
            assertEquals(1, values.count { it.inserted })
            assertEquals(1, values.map { it.id }.distinct().size)
            assertEquals(1, db.durableJobs().observeAll().first().size)
            val accepted = inputs.single { it.id == values.first().id }
            assertEquals(JobEnqueueResult(accepted.id, false), (enqueuer.enqueue(accepted, generation) as AppResult.Success).value)
            val changed = definition(accepted.id, payload = byteArrayOf(9))
            assertEquals(AppResult.Failure(AppError.Business("JOB_ID_CONFLICT")), enqueuer.enqueue(changed, generation))
        } finally { db.close() }
    }

    @Test fun appendWaitsAndFailureCancelsItsSuccessors() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            val first = definition(policy = JobUniqueness.APPEND)
            val second = definition(policy = JobUniqueness.APPEND)
            val third = definition(policy = JobUniqueness.APPEND)
            val fourth = definition(policy = JobUniqueness.APPEND)
            for (job in listOf(first, second, third, fourth)) assertTrue(enqueuer.enqueue(job, generation) is AppResult.Success)
            val dao = db.durableJobs()
            db.openHelper.writableDatabase.execSQL("VACUUM")
            assertEquals(listOf(first.id.toString()), dao.ready(100).map { it.id })
            assertEquals(0, dao.claim(second.id.toString(), "too-early", 100))
            assertEquals(1, dao.claim(first.id.toString(), "first", 100))
            assertEquals(1, dao.succeed(first.id.toString(), "first"))
            assertEquals(listOf(second.id.toString()), dao.ready(100).map { it.id })
            assertEquals(1, dao.claim(second.id.toString(), "second", 100))
            assertEquals(1, dao.deadLetter(second.id.toString(), "second", "INVALID"))
            assertEquals("CANCELLED", dao.get(third.id.toString())!!.state)
            assertEquals("PREREQUISITE_FAILED", dao.get(third.id.toString())!!.lastErrorCode)
            assertEquals("CANCELLED", dao.get(fourth.id.toString())!!.state)
            val fresh = definition(policy = JobUniqueness.APPEND)
            assertTrue(enqueuer.enqueue(fresh, generation) is AppResult.Success)
            assertEquals(listOf(fresh.id.toString()), dao.ready(100).map { it.id })
        } finally { db.close() }
    }

    @Test fun replacementIsAtomicAndRefusesRunningJobs() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            val first = definition(policy = JobUniqueness.APPEND)
            val second = definition(policy = JobUniqueness.APPEND)
            assertTrue(enqueuer.enqueue(first, generation) is AppResult.Success)
            assertTrue(enqueuer.enqueue(second, generation) is AppResult.Success)
            val replacement = definition(policy = JobUniqueness.REPLACE)
            assertTrue(enqueuer.enqueue(replacement, generation) is AppResult.Success)
            val dao = db.durableJobs()
            assertEquals("CANCELLED", dao.get(first.id.toString())!!.state)
            assertEquals("CANCELLED", dao.get(second.id.toString())!!.state)
            assertEquals(1, dao.claim(replacement.id.toString(), "running", 100))
            val rejected = definition(policy = JobUniqueness.REPLACE)
            assertEquals(AppResult.Failure(AppError.Business("JOB_ALREADY_RUNNING")), enqueuer.enqueue(rejected, generation))
            assertNull(dao.get(rejected.id.toString()))
            assertEquals("RUNNING", dao.get(replacement.id.toString())!!.state)
            assertEquals(1, dao.succeed(replacement.id.toString(), "running"))
            val queued = definition(policy = JobUniqueness.APPEND)
            assertTrue(enqueuer.enqueue(queued, generation) is AppResult.Success)
            val invalidClock = DurableJobEnqueuer(db, gate, Clock { -1 })
            assertTrue(invalidClock.enqueue(definition(policy = JobUniqueness.REPLACE), generation) is AppResult.Failure)
            assertEquals("QUEUED", dao.get(queued.id.toString())!!.state)
        } finally { db.close() }
    }

    @Test fun closedOrOldSessionCannotEnqueue() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); val generation = gate.openGeneration()!!
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            gate.close(); gate.awaitDrained()
            assertTrue(enqueuer.enqueue(definition(), generation) is AppResult.Failure)
            gate.open()
            assertTrue(enqueuer.enqueue(definition(), generation) is AppResult.Failure)
            assertTrue(db.durableJobs().observeAll().first().isEmpty())
        } finally { db.close() }
    }
}
