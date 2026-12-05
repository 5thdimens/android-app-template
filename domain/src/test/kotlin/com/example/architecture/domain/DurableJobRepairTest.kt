package com.example.architecture.domain

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DurableJobRepairTest {
    private class FakeScheduler : DurableJobScheduler {
        var result: AppResult<Unit> = AppResult.Success(Unit)
        val reconciles = mutableListOf<Long>()
        override suspend fun enqueue(definition: JobDefinition, sessionGeneration: Long) =
            AppResult.Success(JobEnqueueResult(definition.id, true))
        override suspend fun reconcile(): AppResult<Unit> {
            reconciles.add(reconciles.size.toLong())
            return result
        }
    }

    @Test fun validatesInterval() {
        assertThrows(IllegalArgumentException::class.java) { DurableJobRepair(FakeScheduler(), 0) }
    }

    @Test fun repairsImmediatelyThenPeriodicallyWhileEnabled() = runTest {
        val scheduler = FakeScheduler()
        val enabled = MutableStateFlow(false)
        val repair = launch { DurableJobRepair(scheduler, 60_000).run(enabled) {} }
        runCurrent()
        assertTrue(scheduler.reconciles.isEmpty())
        enabled.value = true
        runCurrent()
        assertEquals(1, scheduler.reconciles.size)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, scheduler.reconciles.size)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(3, scheduler.reconciles.size)
        enabled.value = false
        runCurrent()
        advanceTimeBy(180_000); runCurrent()
        assertEquals(3, scheduler.reconciles.size)
        enabled.value = true
        runCurrent()
        assertEquals(4, scheduler.reconciles.size)
        repair.cancelAndJoin()
    }

    @Test fun reportsFailureEpisodesOnce() = runTest {
        val scheduler = FakeScheduler()
        var failures = 0
        val enabled = MutableStateFlow(false)
        val repair = launch { DurableJobRepair(scheduler, 60_000).run(enabled) { failures++ } }
        scheduler.result = AppResult.Failure(AppError.System("JOB_SCHEDULER_UNAVAILABLE"))
        enabled.value = true
        runCurrent()
        assertEquals(1, failures)
        advanceTimeBy(60_000); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, failures)
        scheduler.result = AppResult.Success(Unit)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, failures)
        scheduler.result = AppResult.Failure(AppError.System("JOB_SCHEDULER_UNAVAILABLE"))
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, failures)
        repair.cancelAndJoin()
    }
}
