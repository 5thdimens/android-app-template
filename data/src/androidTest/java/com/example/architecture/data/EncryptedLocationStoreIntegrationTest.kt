package com.example.architecture.data

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs in the isolated data test package, never against the installed app's data. */
@RunWith(AndroidJUnit4::class)
class EncryptedLocationStoreIntegrationTest {
    @Test fun existingStoreIsMigratedBeforeReactiveReads() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val legacy = context.getDatabasePath("locations.db")
        assertFalse("This test requires a fresh test package", legacy.exists())
        val original = Room.databaseBuilder(context, LocationDatabase::class.java, "locations.db").build()
        try {
            original.locations().insertWithOutbox(LocationRow("integration-sample", 51.5, -0.1, 123L))
        } finally { original.close() }

        val store = LocationStore(context)
        val sample = store.observeSamples().first().single()
        val job = store.observeJobs().first().single()
        assertEquals(51.5, sample.latitude, 0.0)
        assertEquals("integration-sample", job.id)
        assertFalse("Plaintext database should be removed only after verification", legacy.exists())
        val encrypted = context.getDatabasePath("locations-secure.db")
        assertTrue(encrypted.exists())
        val header = ByteArray(16)
        encrypted.inputStream().use { assertEquals(header.size, it.read(header)) }
        assertFalse(String(header, Charsets.US_ASCII).startsWith("SQLite format 3"))
        assertSame(LocationDatabase.get(context), LocationDatabase.get(context))
    }
}
