package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.JobDefinition
import com.example.architecture.foundation.Clock
import com.example.architecture.jobs.JobHandler
import com.example.architecture.jobs.JobHandlerRegistration
import com.example.architecture.jobs.JobHandlerRegistry
import com.example.architecture.jobs.JobOutcome
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobRunnerTest {
    @Test fun serializesAttemptsAndKeepsSessionOpenUntilHandlerExits() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf())
            DurableJobEnqueuer(db, gate, Clock { 100 }).enqueue(job, gate.openGeneration()!!)
            val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>(); var calls = 0
            val handlers = JobHandlerRegistry(listOf(JobHandlerRegistration("SAMPLE", JobHandler { calls++; started.complete(Unit); finish.await(); JobOutcome.Complete })))
            val dao = db.durableJobs()
            val runner = DurableJobRunner(dao, DurableJobExecutor(dao, handlers, Clock { 100 }), gate) { true }
            val first = async { runner.run(job.id.toString()) }; started.await()
            val second = async { runner.run(job.id.toString()) }
            gate.close()
            val drained = async { gate.awaitDrained() }
            kotlinx.coroutines.yield()
            assertFalse(drained.isCompleted)
            finish.complete(Unit)
            assertEquals(DurableRunResult.FINISHED, first.await())
            assertEquals(DurableRunResult.RETRY, second.await())
            drained.await()
            assertEquals(1, calls)
            assertEquals("SUCCEEDED", dao.get(job.id.toString())!!.state)
        } finally { db.close() }
    }

    @Test fun recoversInterruptedAttemptAndHonorsKillSwitchAndRetryTime() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open(); var now = 100L; var enabled = false
        try {
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf())
            DurableJobEnqueuer(db, gate, Clock { now }).enqueue(job, gate.openGeneration()!!)
            val dao = db.durableJobs()
            assertEquals(1, dao.claim(job.id.toString(), "interrupted", now))
            val handlers = JobHandlerRegistry(listOf(JobHandlerRegistration("SAMPLE", JobHandler { JobOutcome.Complete })))
            val runner = DurableJobRunner(dao, DurableJobExecutor(dao, handlers, Clock { now }), gate) { enabled }
            assertEquals(DurableRunResult.RETRY, runner.run(job.id.toString()))
            assertEquals("RUNNING", dao.get(job.id.toString())!!.state)
            enabled = true
            assertEquals(DurableRunResult.RETRY, runner.run(job.id.toString()))
            val retry = dao.get(job.id.toString())!!
            assertEquals("RETRYING", retry.state)
            assertEquals(30_100L, retry.notBeforeMillis)
            assertEquals(DurableRunResult.RETRY, runner.run(job.id.toString()))
            now = retry.notBeforeMillis
            assertEquals(DurableRunResult.FINISHED, runner.run(job.id.toString()))
            assertEquals("SUCCEEDED", dao.get(job.id.toString())!!.state)
        } finally { db.close() }
    }
}
