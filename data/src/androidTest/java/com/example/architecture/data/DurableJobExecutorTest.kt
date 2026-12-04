package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.JobDefinition
import com.example.architecture.domain.JobRetryPolicy
import com.example.architecture.domain.JobUniqueness
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.Clock
import com.example.architecture.jobs.JobHandler
import com.example.architecture.jobs.JobHandlerRegistration
import com.example.architecture.jobs.JobHandlerRegistry
import com.example.architecture.jobs.JobOutcome
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobExecutorTest {
    @Test fun interruptedAttemptsRecoverOnlyWithMatchingTokenAndRespectAttemptLimit() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        var now = 100L
        try {
            val first = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(), "chain", JobUniqueness.APPEND, retry = JobRetryPolicy(maxAttempts = 2))
            val child = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(), "chain", JobUniqueness.APPEND)
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { now })
            for (job in listOf(first, child)) enqueuer.enqueue(job, gate.openGeneration()!!)
            val handlers = JobHandlerRegistry(listOf(JobHandlerRegistration("SAMPLE", JobHandler { throw CancellationException() })))
            val executor = DurableJobExecutor(db.durableJobs(), handlers, Clock { now })
            try { executor.execute(first.id.toString()); fail("Expected cancellation") } catch (_: CancellationException) { }
            val interrupted = db.durableJobs().get(first.id.toString())!!
            assertEquals("RUNNING", interrupted.state)
            assertFalse(executor.recoverInterrupted(first.id.toString(), "stale-token"))
            assertTrue(executor.recoverInterrupted(first.id.toString(), interrupted.runToken!!))
            assertEquals(0, db.durableJobs().succeed(first.id.toString(), interrupted.runToken))
            val retry = db.durableJobs().get(first.id.toString())!!
            assertEquals("RETRYING", retry.state)
            assertEquals("INTERRUPTED", retry.lastErrorCode)
            assertEquals(30_100L, retry.notBeforeMillis)
            now = retry.notBeforeMillis
            try { executor.execute(first.id.toString()); fail("Expected cancellation") } catch (_: CancellationException) { }
            val second = db.durableJobs().get(first.id.toString())!!
            assertFalse(executor.recoverInterrupted(first.id.toString(), interrupted.runToken))
            assertTrue(executor.recoverInterrupted(first.id.toString(), second.runToken!!))
            assertEquals("DEAD_LETTER", db.durableJobs().get(first.id.toString())!!.state)
            assertEquals("CANCELLED", db.durableJobs().get(child.id.toString())!!.state)
            assertFalse(executor.recoverInterrupted(first.id.toString(), second.runToken))
        } finally { db.close() }
    }

    @Test fun claimsOnceAndPersistsRetryAndSuccess() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        var now = 100L
        var calls = 0
        try {
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(7), retry = JobRetryPolicy(maxAttempts = 2))
            DurableJobEnqueuer(db, gate, Clock { now }).enqueue(job, gate.openGeneration()!!)
            val registry = JobHandlerRegistry(listOf(JobHandlerRegistration("SAMPLE", JobHandler { payload ->
                assertArrayEquals(byteArrayOf(7), payload)
                calls++
                if (calls == 1) JobOutcome.Retry else JobOutcome.Complete
            })))
            val executor = DurableJobExecutor(db.durableJobs(), registry, Clock { now })
            val results = List(4) { async(Dispatchers.IO) { executor.execute(job.id.toString()) } }.awaitAll()
            assertEquals(1, results.count { it })
            assertEquals(1, calls)
            val retry = db.durableJobs().get(job.id.toString())!!
            assertEquals("RETRYING", retry.state)
            assertEquals(30_100L, retry.notBeforeMillis)
            assertFalse(executor.execute(job.id.toString()))
            now = retry.notBeforeMillis
            assertTrue(executor.execute(job.id.toString()))
            val done = db.durableJobs().get(job.id.toString())!!
            assertEquals("SUCCEEDED", done.state)
            assertEquals(2, done.attempts)
        } finally { db.close() }
    }

    @Test fun failedAndExhaustedJobsReachDeadLetter() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 1 })
            val failed = JobDefinition(UUID.randomUUID(), "FAILED", byteArrayOf())
            val exhausted = JobDefinition(UUID.randomUUID(), "RETRY", byteArrayOf(), retry = JobRetryPolicy(maxAttempts = 1))
            for (job in listOf(failed, exhausted)) enqueuer.enqueue(job, gate.openGeneration()!!)
            val registry = JobHandlerRegistry(listOf(
                JobHandlerRegistration("FAILED", JobHandler { JobOutcome.Failed(AppError.Business("PRIVATE_DETAIL")) }),
                JobHandlerRegistration("RETRY", JobHandler { throw IllegalStateException("PRIVATE_DETAIL") }),
            ))
            val executor = DurableJobExecutor(db.durableJobs(), registry, Clock { 1 })
            for (job in listOf(failed, exhausted)) assertTrue(executor.execute(job.id.toString()))
            assertEquals("HANDLER_FAILED", db.durableJobs().get(failed.id.toString())!!.lastErrorCode)
            assertEquals("DEAD_LETTER", db.durableJobs().get(exhausted.id.toString())!!.state)
            assertEquals("HANDLER_RETRY", db.durableJobs().get(exhausted.id.toString())!!.lastErrorCode)
        } finally { db.close() }
    }
}
