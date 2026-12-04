package com.example.architecture.jobs

import com.example.architecture.foundation.AppError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class JobHandlersTest {
    @Test fun dispatchesAndDoesNotExposeCallerPayloadToMutation() = runTest {
        val source = byteArrayOf(1, 2)
        val registry = JobHandlerRegistry(listOf(JobHandlerRegistration("SYNC", JobHandler { payload ->
            assertArrayEquals(byteArrayOf(1, 2), payload)
            payload[0] = 9
            JobOutcome.Retry
        })))
        assertEquals(JobOutcome.Retry, registry.execute("SYNC", source))
        assertArrayEquals(byteArrayOf(1, 2), source)
    }
    @Test fun rejectsUnknownInvalidAndOversizedWithoutCallingHandler() = runTest {
        var calls = 0
        val registry = JobHandlerRegistry(listOf(JobHandlerRegistration("SYNC", JobHandler { calls++; JobOutcome.Complete })))
        assertEquals(JobOutcome.Failed(AppError.Business("UNKNOWN_JOB_TYPE")), registry.execute("OTHER"))
        assertEquals(JobOutcome.Failed(AppError.Business("INVALID_JOB_TYPE")), registry.execute("bad/type"))
        assertEquals(JobOutcome.Failed(AppError.Business("JOB_PAYLOAD_TOO_LARGE")), registry.execute("SYNC", ByteArray(JobHandlerRegistry.MAX_PAYLOAD_BYTES + 1)))
        assertEquals(0, calls)
    }
    @Test fun rejectsInvalidAndDuplicateRegistrations() {
        val handler = JobHandler { JobOutcome.Complete }
        assertThrows(IllegalArgumentException::class.java) { JobHandlerRegistry(listOf(JobHandlerRegistration("bad", handler))) }
        assertThrows(IllegalArgumentException::class.java) { JobHandlerRegistry(listOf(JobHandlerRegistration("SYNC", handler), JobHandlerRegistration("SYNC", handler))) }
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun cancellationPropagatesToHandler() = runTest {
        val entered = CompletableDeferred<Unit>()
        val registry = JobHandlerRegistry(listOf(JobHandlerRegistration("WAIT", JobHandler { entered.complete(Unit); CompletableDeferred<Unit>().await(); JobOutcome.Complete })))
        val job = async { registry.execute("WAIT") }
        runCurrent(); entered.await(); job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }
}
