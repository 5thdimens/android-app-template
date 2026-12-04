package com.example.architecture

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.LocationSample
import com.example.architecture.domain.SampleSource
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionRuntime
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionCleanupFixtureTest {
    @Test fun cleanupWaitsForCaptureAndRejectsOldCallbacks() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.example.architecture.fixture")
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java)
        val gate = SessionRuntime.gate
        withTimeout(20_000) { gate.isOpen.first { it } }
        val oldGeneration = gate.openGeneration()!!
        assertTrue(entry.repository().record(LocationSample(1.0, 2.0, 1234, SampleSource.DEMO)) is AppResult.Success)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val capture = async {
            gate.withPermitForGeneration(oldGeneration) {
                entered.complete(Unit)
                release.await()
                entry.repository().record(LocationSample(3.0, 4.0, 5678, SampleSource.DEMO))
            }
        }
        entered.await()
        val cleanup = async { entry.cleanupCoordinator().clearSession() }
        withTimeout(20_000) { gate.isOpen.first { !it } }
        assertFalse("Cleanup should wait for the admitted capture", cleanup.isCompleted)
        release.complete(Unit)
        val captureResult = capture.await() as AppResult.Success
        assertTrue(captureResult.value is AppResult.Failure)
        assertTrue(withTimeout(30_000) { cleanup.await() } is AppResult.Success)
        assertTrue(entry.repository().observeSamples().first().isEmpty())
        assertTrue(entry.monitor().observeJobs().first().isEmpty())
        assertTrue(gate.withPermitForGeneration(oldGeneration) {
            entry.repository().record(LocationSample(5.0, 6.0, 9999, SampleSource.DEMO))
        } is AppResult.Failure)
        assertTrue(entry.repository().observeSamples().first().isEmpty())
    }
}
