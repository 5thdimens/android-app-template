package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import com.example.architecture.foundation.DiagnosticEvent
import com.example.architecture.foundation.DiagnosticReason
import com.example.architecture.foundation.DiagnosticType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncProcessorTest {
    @Test fun failureDoesNotStarveLaterJobsAndRetriesAreBounded() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        try {
            val dao = db.locations()
            dao.insertWithOutbox(LocationRow("unavailable", 1.0, 1.0, 1))
            dao.insertWithOutbox(LocationRow("healthy", 2.0, 2.0, 2))
            val calls = mutableListOf<String>()
            val processor = SyncProcessor(dao) { row ->
                calls.add(row.id)
                if (row.id == "unavailable") throw IOException("offline") else 204
            }
            assertTrue(processor.run())
            var jobs = dao.observeOutbox().first().associateBy { it.locationId }
            assertEquals("RETRYING", jobs.getValue("unavailable").state)
            assertEquals("SUCCEEDED", jobs.getValue("healthy").state)
            assertEquals(listOf("unavailable", "healthy"), calls)
            repeat(3) { assertTrue(processor.run()) }
            assertFalse(processor.run())
            jobs = dao.observeOutbox().first().associateBy { it.locationId }
            assertEquals("DEAD_LETTER", jobs.getValue("unavailable").state)
            assertEquals(5, jobs.getValue("unavailable").attempts)
            assertEquals(1, jobs.getValue("healthy").attempts)
        } finally { db.close() }
    }

    @Test fun killSwitchLeavesRemainingJobsQueuedUntilResumed() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        try {
            val dao = db.locations()
            dao.insertWithOutbox(LocationRow("first", 1.0, 1.0, 1))
            dao.insertWithOutbox(LocationRow("second", 1.0, 1.0, 2))
            var enabled = true
            val processor = SyncProcessor(dao, { enabled }) { enabled = false; 204 }
            assertFalse(processor.run())
            var jobs = dao.observeOutbox().first().associateBy { it.locationId }
            assertEquals("SUCCEEDED", jobs.getValue("first").state)
            assertEquals("QUEUED", jobs.getValue("second").state)
            assertEquals(0, jobs.getValue("second").attempts)
            enabled = true
            assertFalse(processor.run())
            jobs = dao.observeOutbox().first().associateBy { it.locationId }
            assertEquals("SUCCEEDED", jobs.getValue("second").state)
        } finally { db.close() }
    }

    @Test fun interruptedAndNonRetryableJobsHaveExplicitTerminalStates() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        try {
            val dao = db.locations()
            for ((index, id) in listOf("interrupted", "conflict", "rate-limit").withIndex()) {
                dao.insertWithOutbox(LocationRow(id, 1.0, 1.0, index.toLong()))
            }
            dao.update("interrupted", "RUNNING", 5)
            val calls = mutableListOf<String>()
            val events = mutableListOf<DiagnosticEvent>()
            val processor = SyncProcessor(dao, onDeadLetter = { events.add(it) }) { row -> calls.add(row.id); if (row.id == "conflict") 409 else 429 }
            assertTrue(processor.run())
            val jobs = dao.observeOutbox().first().associateBy { it.locationId }
            assertEquals("DEAD_LETTER", jobs.getValue("interrupted").state)
            assertEquals(5, jobs.getValue("interrupted").attempts)
            assertEquals("DEAD_LETTER", jobs.getValue("conflict").state)
            assertEquals("RETRYING", jobs.getValue("rate-limit").state)
            assertFalse(calls.contains("interrupted"))
            assertEquals(listOf(
                DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, DiagnosticReason.ATTEMPTS_EXHAUSTED, 5),
                DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, DiagnosticReason.NON_RETRYABLE, 1),
            ), events)
        } finally { db.close() }
    }
}
