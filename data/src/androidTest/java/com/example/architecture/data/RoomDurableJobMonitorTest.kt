package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.DurableJobState
import com.example.architecture.domain.JobDefinition
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomDurableJobMonitorTest {
    @Test fun observesPersistedTransitionsAndHidesHistoryWhenSessionCloses() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val monitor = RoomDurableJobMonitor(gate) { db.durableJobs() }
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(1, 2, 3))
            DurableJobEnqueuer(db, gate, Clock { 100 }).enqueue(job, gate.openGeneration()!!)
            val queued = monitor.observeJobs().first().single()
            assertEquals(job.id, queued.id)
            assertEquals(DurableJobState.QUEUED, queued.state)
            assertEquals(0, queued.attempts)
            val dao = db.durableJobs()
            assertEquals(1, dao.claim(job.id.toString(), "token", 100))
            val running = monitor.observeJobs().first().single()
            assertEquals(DurableJobState.RUNNING, running.state)
            assertEquals(1, running.attempts)
            assertEquals(1, dao.deadLetter(job.id.toString(), "token", "HANDLER_FAILED"))
            val dead = monitor.observeJobs().first().single()
            assertEquals(DurableJobState.DEAD_LETTER, dead.state)
            assertEquals("HANDLER_FAILED", dead.lastErrorCode)
            gate.close()
            assertTrue(monitor.observeJobs().first().isEmpty())
            gate.awaitDrained(); gate.open()
            assertEquals(DurableJobState.DEAD_LETTER, monitor.observeJobs().first().single().state)
        } finally { db.close() }
    }
}
