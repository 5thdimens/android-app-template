package com.example.architecture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.architecture.data.SyncWorker
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionRuntime
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrackingSessionGateTest {
    @Test fun activeTrackingStopsWhenSessionCloses() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated fixture package", context.packageName == "com.example.architecture.fixture")
        assertEquals(PackageManager.PERMISSION_GRANTED, ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val tracker = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java).tracker()
        try {
            withTimeout(15_000) { SessionRuntime.gate.isOpen.first { it } }
            var started: AppResult<Unit>? = null
            scenario.onActivity { started = tracker.start(TrackingMode.PASSIVE) }
            assertTrue("Tracking should start from the visible activity", started is AppResult.Success)
            val running = withTimeout(30_000) { tracker.status.first { it is TrackingStatus.Active || it is TrackingStatus.Failed } }
            assertTrue("Tracking did not become active: $running", running is TrackingStatus.Active)
            SessionRuntime.gate.close()
            val stopped = withTimeout(15_000) { tracker.status.first { it is TrackingStatus.Stopped || it is TrackingStatus.Failed } }
            assertEquals(TrackingStatus.Stopped, stopped)
            withTimeout(10_000) { SessionRuntime.gate.awaitDrained() }
            assertTrue(tracker.start(TrackingMode.PASSIVE) is AppResult.Failure)
            assertEquals(TrackingStatus.Failed(TrackingFailure.SESSION_UNAVAILABLE), tracker.status.value)
        } finally {
            SessionRuntime.gate.open()
            tracker.stop()
            scenario.close()
        }
    }
    @Test fun serviceWaitsForSessionDuringStartup() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated fixture package", context.packageName == "com.example.architecture.fixture")
        assertEquals(PackageManager.PERMISSION_GRANTED, ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val tracker = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java).tracker()
        try {
            withTimeout(15_000) { SessionRuntime.gate.isOpen.first { it } }
            SessionRuntime.gate.close()
            withTimeout(10_000) { SessionRuntime.gate.awaitDrained() }
            scenario.onActivity { activity ->
                val intent = Intent().setClassName(activity, "com.example.architecture.location.LocationTrackingService")
                    .setAction("com.example.architecture.location.START").putExtra("mode", TrackingMode.PASSIVE.name)
                    .putExtra("tracking-generation", activity.getSharedPreferences("tracking_state", Context.MODE_PRIVATE).getLong("generation", 0L))
                ContextCompat.startForegroundService(activity, intent)
            }
            val waiting = withTimeout(15_000) { tracker.status.first { it is TrackingStatus.Starting || it is TrackingStatus.Failed } }
            assertTrue("Service did not wait for the session: $waiting", waiting is TrackingStatus.Starting)
            SessionRuntime.gate.open()
            val running = withTimeout(15_000) { tracker.status.first { it is TrackingStatus.Active || it is TrackingStatus.Failed } }
            assertTrue("Service did not resume after session recovery: $running", running is TrackingStatus.Active)
            tracker.stop()
            assertEquals(TrackingStatus.Stopped, withTimeout(15_000) { tracker.status.first { it is TrackingStatus.Stopped || it is TrackingStatus.Failed } })
        } finally {
            if (!SessionRuntime.gate.isOpen.value) { SessionRuntime.gate.awaitDrained(); SessionRuntime.gate.open() }
            tracker.stop()
            scenario.close()
        }
    }

    @Test fun cleanupStopsTrackingInvalidatesOldStartsAndCancelsLateJobs() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated fixture package", context.packageName == "com.example.architecture.fixture")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java)
        val tracker = entry.tracker()
        val manager = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences("tracking_state", Context.MODE_PRIVATE)
        fun delayedWork() = OneTimeWorkRequestBuilder<SyncWorker>().setInitialDelay(1, TimeUnit.HOURS).build()
        suspend fun expectCancelled(id: java.util.UUID) = withTimeout(10_000) {
            while (manager.getWorkInfoById(id).get()?.state != WorkInfo.State.CANCELLED) delay(100)
        }
        try {
            withTimeout(15_000) { SessionRuntime.gate.isOpen.first { it } }
            scenario.onActivity { assertTrue(tracker.start(TrackingMode.PASSIVE) is AppResult.Success) }
            assertTrue(withTimeout(30_000) { tracker.status.first { it is TrackingStatus.Active || it is TrackingStatus.Failed } } is TrackingStatus.Active)
            val oldGeneration = prefs.getLong("generation", 0)
            val first = delayedWork()
            manager.enqueueUniqueWork("sync-locations", ExistingWorkPolicy.REPLACE, first).result.get()
            SessionRuntime.gate.close()
            assertTrue(entry.cleanupSteps().stopProducers() is AppResult.Success)
            expectCancelled(first.id)
            assertFalse(prefs.getBoolean("active", true))
            assertEquals(oldGeneration + 1, prefs.getLong("generation", 0))
            val late = delayedWork()
            manager.enqueueUniqueWork("sync-locations", ExistingWorkPolicy.REPLACE, late).result.get()
            assertTrue(entry.cleanupSteps().clearJobs() is AppResult.Success)
            expectCancelled(late.id)
            SessionRuntime.gate.awaitDrained()
            SessionRuntime.gate.open()
            scenario.onActivity { activity ->
                val intent = Intent().setClassName(activity, "com.example.architecture.location.LocationTrackingService")
                    .setAction("com.example.architecture.location.START").putExtra("mode", TrackingMode.PASSIVE.name)
                    .putExtra("tracking-generation", oldGeneration)
                ContextCompat.startForegroundService(activity, intent)
            }
            delay(1500)
            assertFalse(prefs.getBoolean("active", false))
            assertEquals(TrackingStatus.Stopped, tracker.status.value)
            scenario.onActivity { assertTrue(tracker.start(TrackingMode.PASSIVE) is AppResult.Success) }
            assertTrue(withTimeout(30_000) { tracker.status.first { it is TrackingStatus.Active || it is TrackingStatus.Failed } } is TrackingStatus.Active)
        } finally {
            if (!SessionRuntime.gate.isOpen.value) { SessionRuntime.gate.awaitDrained(); SessionRuntime.gate.open() }
            tracker.stop()
            scenario.close()
        }
    }

    @Test fun cleanupClearsSessionSecretsAndCacheButPreservesEncryptionKeys() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated fixture package", context.packageName == "com.example.architecture.fixture")
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java)
        val vault = entry.vault()
        val cache = entry.cache()
        withTimeout(15_000) { SessionRuntime.gate.isOpen.first { it } }
        assertTrue(vault.write("auth-session", byteArrayOf(1)) is AppResult.Success)
        assertTrue(vault.write("debug-sync-session", byteArrayOf(2)) is AppResult.Success)
        assertTrue(cache.put("fixture", byteArrayOf(3)) is AppResult.Success)
        val databaseKeyPresent = (vault.read("database-key") as AppResult.Success).value != null
        val logKeyPresent = (vault.read("diagnostic-log-key") as AppResult.Success).value != null
        try {
            assertTrue(entry.cleanupSteps().clearCredentials() is AppResult.Failure)
            SessionRuntime.gate.close()
            assertTrue(entry.cleanupSteps().clearCredentials() is AppResult.Success)
            assertTrue(entry.cleanupSteps().clearCache() is AppResult.Success)
            assertNull((vault.read("auth-session") as AppResult.Success).value)
            assertNull((vault.read("debug-sync-session") as AppResult.Success).value)
            assertNull((cache.get("fixture") as AppResult.Success).value)
            assertEquals(databaseKeyPresent, (vault.read("database-key") as AppResult.Success).value != null)
            assertEquals(logKeyPresent, (vault.read("diagnostic-log-key") as AppResult.Success).value != null)
        } finally {
            SessionRuntime.gate.awaitDrained()
            SessionRuntime.gate.open()
        }
    }

    @Test fun immediateCleanupAfterStartDoesNotRestartTrackingOrCrash() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires the isolated fixture package", context.packageName == "com.example.architecture.fixture")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java)
        val tracker = entry.tracker()
        val prefs = context.getSharedPreferences("tracking_state", Context.MODE_PRIVATE)
        try {
            withTimeout(15_000) { SessionRuntime.gate.isOpen.first { it } }
            repeat(5) {
                // Close the gate before Android can deliver the queued service start.
                scenario.onActivity {
                    assertTrue(tracker.start(TrackingMode.PASSIVE) is AppResult.Success)
                    runBlocking { SessionRuntime.gate.close() }
                }
                assertTrue(entry.cleanupSteps().stopProducers() is AppResult.Success)
                SessionRuntime.gate.awaitDrained()
                SessionRuntime.gate.open()
                delay(1000)
                assertFalse("A pre-cleanup request reactivated tracking", prefs.getBoolean("active", false))
                assertEquals(TrackingStatus.Stopped, tracker.status.value)
            }
        } finally {
            if (!SessionRuntime.gate.isOpen.value) { SessionRuntime.gate.awaitDrained(); SessionRuntime.gate.open() }
            tracker.stop()
            scenario.close()
        }
    }

}
