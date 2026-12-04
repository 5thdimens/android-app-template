package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.JobDefinition
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableJobReconcilerTest {
    @Test fun reschedulesAllActiveJobsAndCanRetryFailures() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val jobs = List(3) { JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf()) }
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            for (job in jobs) enqueuer.enqueue(job, gate.openGeneration()!!)
            val dao = db.durableJobs()
            assertEquals(1, dao.claim(jobs[2].id.toString(), "done", 100))
            assertEquals(1, dao.succeed(jobs[2].id.toString(), "done"))
            var fail = true
            val seen = mutableListOf<UUID>()
            val reconciler = DurableJobReconciler(dao, gate, DurableWorkAdmission { id ->
                seen += id
                if (id == jobs[0].id && fail) throw IOException()
            })
            assertTrue(reconciler.reconcile() is AppResult.Failure)
            assertEquals(jobs.take(2).map { it.id }.toSet(), seen.toSet())
            fail = false; seen.clear()
            assertTrue(reconciler.reconcile() is AppResult.Success)
            assertEquals(jobs.take(2).map { it.id }.toSet(), seen.toSet())
            gate.close(); gate.awaitDrained(); seen.clear()
            assertTrue(reconciler.reconcile() is AppResult.Failure)
            assertTrue(seen.isEmpty())
        } finally { db.close() }
    }
}
