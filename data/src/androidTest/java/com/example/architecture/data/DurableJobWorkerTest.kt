package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.example.architecture.domain.JobDefinition
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionRuntime
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobWorkerTest {
    @Test fun dispatchesPersistedJobAndDeadLettersUnknownType() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.example.architecture.data.test")
        val gate = SessionRuntime.gate; gate.open()
        val db = LocationDatabase.get(context)
        val jobs = listOf(JobDefinition(UUID.randomUUID(), SYNC_LOCATIONS, byteArrayOf()), JobDefinition(UUID.randomUUID(), "UNKNOWN", byteArrayOf()))
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { System.currentTimeMillis() })
            for (job in jobs) enqueuer.enqueue(job, gate.openGeneration()!!)
            for (job in jobs) {
                val worker = TestListenableWorkerBuilder<DurableJobWorker>(context).setInputData(workDataOf(DURABLE_JOB_ID to job.id.toString())).build()
                assertEquals(ListenableWorker.Result.success(), worker.doWork())
            }
            assertEquals("SUCCEEDED", db.durableJobs().get(jobs[0].id.toString())!!.state)
            assertEquals("DEAD_LETTER", db.durableJobs().get(jobs[1].id.toString())!!.state)
        } finally {
            gate.close(); gate.awaitDrained()
            for (job in jobs) db.openHelper.writableDatabase.execSQL("DELETE FROM durable_jobs WHERE id = ?", arrayOf(job.id.toString()))
        }
    }

    @Test fun rejectsInvalidIdAndRetriesWhenSessionClosed() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.example.architecture.data.test")
        val gate = SessionRuntime.gate; gate.close(); gate.awaitDrained()
        val invalid = TestListenableWorkerBuilder<DurableJobWorker>(context).setInputData(workDataOf(DURABLE_JOB_ID to "bad")).build()
        assertEquals(ListenableWorker.Result.failure(), invalid.doWork())
        val valid = TestListenableWorkerBuilder<DurableJobWorker>(context).setInputData(workDataOf(DURABLE_JOB_ID to UUID.randomUUID().toString())).build()
        assertEquals(ListenableWorker.Result.retry(), valid.doWork())
    }
}
