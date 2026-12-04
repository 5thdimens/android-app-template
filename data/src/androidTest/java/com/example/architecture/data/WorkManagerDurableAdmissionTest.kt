package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import com.example.architecture.domain.*
import com.example.architecture.foundation.Clock
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkManagerDurableAdmissionTest {
    @Test fun mapsConstraintsAndDelayWithoutSendingPayload() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 100 })
            val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(1, 2), constraints = JobConstraints(JobNetwork.UNMETERED, true, true))
            enqueuer.enqueue(job, gate.openGeneration()!!)
            val dao = db.durableJobs()
            assertEquals(1, dao.claim(job.id.toString(), "token", 100))
            assertEquals(1, dao.retryOrDeadLetter(job.id.toString(), "token", 1_000, "RETRY"))
            val submitted = mutableListOf<Pair<String, OneTimeWorkRequest>>()
            val admission = WorkManagerDurableAdmission(dao, Clock { 200 }, SyncWorker::class.java) { name, request -> submitted += name to request }
            admission.ensureScheduled(job.id)
            admission.ensureScheduled(job.id)
            assertEquals(2, submitted.size)
            assertEquals(durableWorkName(job.id), submitted[0].first)
            assertEquals(submitted[0].first, submitted[1].first)
            val request = submitted[0].second
            assertTrue(DURABLE_JOB_TAG in request.tags)
            assertEquals(job.id.toString(), request.workSpec.input.getString(DURABLE_JOB_ID))
            assertEquals(setOf(DURABLE_JOB_ID), request.workSpec.input.keyValueMap.keys)
            assertEquals(800L, request.workSpec.initialDelay)
            assertEquals(NetworkType.UNMETERED, request.workSpec.constraints.requiredNetworkType)
            assertTrue(request.workSpec.constraints.requiresCharging())
            assertTrue(request.workSpec.constraints.requiresBatteryNotLow())
            assertEquals(1, dao.claim(job.id.toString(), "next", 1_000))
            assertEquals(1, dao.succeed(job.id.toString(), "next"))
            admission.ensureScheduled(job.id)
            assertEquals(2, submitted.size)
        } finally { db.close() }
    }

    @Test fun mapsNetworkPolicies() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
        val gate = SessionGate(); gate.open()
        try {
            val enqueuer = DurableJobEnqueuer(db, gate, Clock { 10 })
            val requests = mutableListOf<OneTimeWorkRequest>()
            val admission = WorkManagerDurableAdmission(db.durableJobs(), Clock { 10 }, SyncWorker::class.java) { _, request -> requests += request }
            for (network in JobNetwork.entries) {
                val job = JobDefinition(UUID.randomUUID(), "SAMPLE", byteArrayOf(), constraints = JobConstraints(network))
                enqueuer.enqueue(job, gate.openGeneration()!!)
                admission.ensureScheduled(job.id)
            }
            assertEquals(listOf(NetworkType.NOT_REQUIRED, NetworkType.CONNECTED, NetworkType.UNMETERED), requests.map { it.workSpec.constraints.requiredNetworkType })
        } finally { db.close() }
    }
}
