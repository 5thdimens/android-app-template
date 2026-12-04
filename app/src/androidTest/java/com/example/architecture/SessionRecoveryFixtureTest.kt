package com.example.architecture

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.data.AndroidCleanupMarker
import com.example.architecture.domain.LocationSample
import com.example.architecture.domain.SampleSource
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.SessionRuntime
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Run each phase in its own fixture process; ordinary instrumentation skips both. */
@RunWith(AndroidJUnit4::class)
class SessionRecoveryFixtureTest {
    private fun entry(phase: String): FixtureTrackingEntryPoint {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(context.packageName == "com.example.architecture.fixture")
        assumeTrue(InstrumentationRegistry.getArguments().getString("recovery_phase") == phase)
        return EntryPointAccessors.fromApplication(context.applicationContext, FixtureTrackingEntryPoint::class.java)
    }
    private fun keyDigest(bytes: ByteArray): String = try {
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    } finally { bytes.fill(0) }

    @Test fun prepareInterruptedCleanup() = runBlocking {
        val entry = entry("prepare")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(20_000) { SessionRuntime.gate.isOpen.first { it } }
        assertTrue(entry.repository().record(LocationSample(1.0, 2.0, 1234, SampleSource.DEMO)) is AppResult.Success)
        assertTrue(entry.repository().observeSamples().first().isNotEmpty())
        assertTrue(entry.vault().write("auth-session", byteArrayOf(1)) is AppResult.Success)
        assertTrue(entry.vault().write("debug-sync-session", byteArrayOf(2)) is AppResult.Success)
        assertTrue(entry.cache().put("recovery-test", byteArrayOf(3)) is AppResult.Success)
        val key = (entry.vault().read("database-key") as AppResult.Success).value!!
        assertTrue(context.getSharedPreferences("recovery_fixture", 0).edit().putString("key_digest", keyDigest(key)).commit())
        SessionRuntime.gate.close()
        SessionRuntime.gate.awaitDrained()
        assertTrue(AndroidCleanupMarker(context.noBackupFilesDir).begin() is AppResult.Success)
    }

    @Test fun verifyInterruptedCleanupResumed() = runBlocking {
        val entry = entry("verify")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(30_000) { SessionRuntime.gate.isOpen.first { it } }
        assertFalse((AndroidCleanupMarker(context.noBackupFilesDir).pending() as AppResult.Success).value)
        assertTrue(entry.repository().observeSamples().first().isEmpty())
        assertTrue(entry.monitor().observeJobs().first().isEmpty())
        assertNull((entry.vault().read("auth-session") as AppResult.Success).value)
        assertNull((entry.vault().read("debug-sync-session") as AppResult.Success).value)
        assertNull((entry.cache().get("recovery-test") as AppResult.Success).value)
        val key = (entry.vault().read("database-key") as AppResult.Success).value!!
        assertEquals(context.getSharedPreferences("recovery_fixture", 0).getString("key_digest", null), keyDigest(key))
    }
}
