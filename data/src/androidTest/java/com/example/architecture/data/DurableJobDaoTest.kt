package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal fun sampleDurableJob(id: String, maxAttempts: Int = 2, retryStrategy: String = "EXPONENTIAL_BACKOFF") = DurableJobRow(
    id = id, type = "PURGE_CACHE", payload = byteArrayOf(1, 2), uniqueName = null, uniquenessPolicy = "KEEP_EXISTING",
    network = "NONE", requiresCharging = false, requiresBatteryNotLow = true, retryStrategy = retryStrategy,
    initialDelayMillis = 30_000, maxAttempts = maxAttempts, state = "QUEUED", attempts = 0,
    enqueuedAtMillis = 100, notBeforeMillis = 100, runToken = null, lastErrorCode = null,
)

@RunWith(AndroidJUnit4::class)
class DurableJobDaoTest {
    @Test fun claimsAreExclusiveAndStaleAttemptsCannotChangeNewerWork() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        try {
            val dao = db.durableJobs()
            dao.insert(sampleDurableJob("one"))
            assertTrue(dao.ready(99).isEmpty())
            val claims = listOf("first", "second").map { token -> async(Dispatchers.IO) { token to dao.claim("one", token, 100) } }.awaitAll()
            assertEquals(1, claims.sumOf { it.second })
            val winner = claims.single { it.second == 1 }.first
            val loser = claims.single { it.second == 0 }.first
            assertEquals(0, dao.succeed("one", loser))
            assertEquals(1, dao.retryOrDeadLetter("one", winner, 200, "OFFLINE"))
            assertEquals("RETRYING", dao.get("one")!!.state)
            assertTrue(dao.ready(199).isEmpty())
            assertEquals(1, dao.ready(200).size)
            assertEquals(1, dao.claim("one", "next", 200))
            assertEquals(0, dao.succeed("one", winner))
            assertEquals(1, dao.retryOrDeadLetter("one", "next", 300, "OFFLINE"))
            val final = dao.get("one")!!
            assertEquals("DEAD_LETTER", final.state)
            assertEquals(2, final.attempts)
            assertNull(final.runToken)
            assertEquals("OFFLINE", final.lastErrorCode)
            assertTrue(dao.ready(300).isEmpty())
        } finally { db.close() }
    }

    @Test fun noRetryAndNonretryableFailuresAreTerminal() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        try {
            val dao = db.durableJobs()
            dao.insert(sampleDurableJob("none", retryStrategy = "NONE"))
            dao.insert(sampleDurableJob("invalid"))
            assertEquals(1, dao.claim("none", "a", 100))
            assertEquals(1, dao.retryOrDeadLetter("none", "a", 200, "OFFLINE"))
            assertEquals("DEAD_LETTER", dao.get("none")!!.state)
            assertEquals(1, dao.claim("invalid", "b", 100))
            assertEquals(1, dao.deadLetter("invalid", "b", "INVALID"))
            assertEquals("DEAD_LETTER", dao.get("invalid")!!.state)
        } finally { db.close() }
    }

    @Test fun storedJobSurvivesDatabaseReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "durable-job-test.db"
        context.deleteDatabase(name)
        try {
            val first = Room.databaseBuilder(context, LocationDatabase::class.java, name).build()
            first.durableJobs().insert(sampleDurableJob("persisted"))
            first.close()
            val second = Room.databaseBuilder(context, LocationDatabase::class.java, name).build()
            try {
                val job = second.durableJobs().observeAll().first().single()
                assertEquals("persisted", job.id)
                assertArrayEquals(byteArrayOf(1, 2), job.payload)
                assertEquals("QUEUED", job.state)
            } finally { second.close() }
        } finally { context.deleteDatabase(name) }
    }
}
