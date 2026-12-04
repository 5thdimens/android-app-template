package com.example.architecture.session

import com.example.architecture.foundation.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionCleanupCoordinatorTest {
    @Test fun startupIsClosedUntilRecoveryChecksMarker() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        assertFalse(gate.isOpen.value)
        assertTrue(gate.withPermit { 1 } is AppResult.Failure)
        assertTrue(SessionCleanupCoordinator(gate, marker, steps).recover() is AppResult.Success)
        assertTrue(gate.isOpen.value)
        assertEquals(1, (gate.withPermit { 1 } as AppResult.Success).value)
        assertTrue(steps.calls.isEmpty())
    }

    @Test fun delayedWorkCannotEnterANewSession() = runTest {
        val gate = SessionGate()
        gate.open()
        val old = gate.openGeneration()!!
        gate.close(); gate.awaitDrained(); gate.open()
        var ran = false
        assertTrue(gate.withPermitForGeneration(old) { ran = true } is AppResult.Failure)
        assertFalse(ran)
        val current = gate.openGeneration()!!
        assertTrue(gate.withPermitForGeneration(current) { ran = true } is AppResult.Success)
        assertTrue(ran)
    }

    @Test fun cleanupClosesGateStopsProducersAndWaitsForActiveWork() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        val coordinator = SessionCleanupCoordinator(gate, marker, steps)
        coordinator.recover()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val work = async { gate.withPermit { entered.complete(Unit); release.await() } }
        entered.await()
        val cleanup = async { coordinator.clearSession() }
        runCurrent()
        assertTrue(marker.flag)
        assertFalse(gate.isOpen.value)
        assertTrue(gate.withPermit { 2 } is AppResult.Failure)
        assertEquals(listOf("stop"), steps.calls)
        release.complete(Unit); work.await()
        assertTrue(cleanup.await() is AppResult.Success)
        assertEquals(listOf("stop", "jobs", "records", "credentials", "cache"), steps.calls)
        assertFalse(marker.flag); assertTrue(gate.isOpen.value)
    }

    @Test fun failureKeepsMarkerAndGateClosedThenRecoveryRepeatsSteps() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps(failAt = "credentials")
        val coordinator = SessionCleanupCoordinator(gate, marker, steps)
        coordinator.recover()
        assertTrue(coordinator.clearSession() is AppResult.Failure)
        assertTrue(marker.flag); assertFalse(gate.isOpen.value)
        assertEquals(listOf("stop", "jobs", "records", "credentials"), steps.calls)
        steps.failAt = null
        val restartedGate = SessionGate()
        val restarted = SessionCleanupCoordinator(restartedGate, marker, steps)
        assertTrue(restarted.recover() is AppResult.Success)
        assertEquals(listOf("stop", "jobs", "records", "credentials", "stop", "jobs", "records", "credentials", "cache"), steps.calls)
        assertFalse(marker.flag); assertTrue(restartedGate.isOpen.value)
    }

    @Test fun cancellationLeavesMarkerAndReleasesPermits() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        steps.blockRecords = { entered.complete(Unit); release.await() }
        val coordinator = SessionCleanupCoordinator(gate, marker, steps)
        coordinator.recover()
        val cleanup = async { coordinator.clearSession() }
        entered.await(); cleanup.cancelAndJoin()
        assertTrue(marker.flag); assertFalse(gate.isOpen.value)
        steps.blockRecords = null
        assertTrue(coordinator.recover() is AppResult.Success)
        assertFalse(marker.flag); assertTrue(gate.isOpen.value)
        val work = async { gate.withPermit { awaitCancellation() } }
        runCurrent(); work.cancelAndJoin()
        gate.close(); gate.awaitDrained(); gate.open()
        assertTrue(gate.isOpen.value)
    }

    @Test fun duplicateRequestDuringCleanupCannotStartAnotherWipe() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        steps.blockRecords = { entered.complete(Unit); release.await() }
        val coordinator = SessionCleanupCoordinator(gate, marker, steps)
        coordinator.recover()
        val first = async { coordinator.clearSession() }
        entered.await()
        assertTrue(coordinator.clearSession() is AppResult.Failure)
        release.complete(Unit)
        assertTrue(first.await() is AppResult.Success)
        assertEquals(listOf("stop", "jobs", "records", "credentials", "cache"), steps.calls)
    }

    @Test fun markerWriteWithAmbiguousResultKeepsGateClosedUntilRecovery() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        val coordinator = SessionCleanupCoordinator(gate, marker, steps)
        coordinator.recover()
        marker.failBeginAfterWrite = true
        assertTrue(coordinator.clearSession() is AppResult.Failure)
        assertTrue(marker.flag)
        assertFalse(gate.isOpen.value)
        assertTrue(steps.calls.isEmpty())
        marker.failBeginAfterWrite = false
        assertTrue(coordinator.recover() is AppResult.Success)
        assertFalse(marker.flag)
        assertTrue(gate.isOpen.value)
    }

    @Test fun unreadableMarkerFailsClosedWithoutRunningCleanup() = runTest {
        val gate = SessionGate(); val marker = MemoryMarker(); val steps = FakeSteps()
        marker.fail = true
        val result = SessionCleanupCoordinator(gate, marker, steps).recover()
        assertTrue(result is AppResult.Failure)
        assertFalse(gate.isOpen.value)
        assertTrue(steps.calls.isEmpty())
    }

    private class MemoryMarker : CleanupMarker {
        var flag = false; var fail = false; var failBeginAfterWrite = false
        private fun error() = AppResult.Failure(AppError.System("MARKER_FAILED"))
        override suspend fun pending(): AppResult<Boolean> = if (fail) error() else AppResult.Success(flag)
        override suspend fun begin(): AppResult<Unit> = if (fail) error() else {
            flag = true
            if (failBeginAfterWrite) error() else AppResult.Success(Unit)
        }
        override suspend fun finish(): AppResult<Unit> = if (fail) error() else { flag = false; AppResult.Success(Unit) }
    }
    private class FakeSteps(var failAt: String? = null) : CleanupSteps {
        val calls = mutableListOf<String>()
        var blockRecords: (suspend () -> Unit)? = null
        private fun result(name: String): AppResult<Unit> {
            calls.add(name)
            return if (name == failAt) AppResult.Failure(AppError.System("STEP_FAILED")) else AppResult.Success(Unit)
        }
        override suspend fun stopProducers() = result("stop")
        override suspend fun clearJobs() = result("jobs")
        override suspend fun clearRecords(): AppResult<Unit> { blockRecords?.invoke(); return result("records") }
        override suspend fun clearCredentials() = result("credentials")
        override suspend fun clearCache() = result("cache")
    }
}
