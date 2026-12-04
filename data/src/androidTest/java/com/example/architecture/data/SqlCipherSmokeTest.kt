package com.example.architecture.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class SqlCipherSmokeTest {
    @Test fun encryptedRoomRoundTripAndWrongKeyPreserveFile() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "sqlcipher-smoke.db"
        context.deleteDatabase(name)
        System.loadLibrary("sqlcipher")
        val key = ByteArray(32) { (it + 1).toByte() }
        fun open(password: ByteArray) = Room.databaseBuilder(context, LocationDatabase::class.java, name)
            .openHelperFactory(SupportOpenHelperFactory(password)).addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4).build()
        try {
            val first = open(key)
            try {
                first.locations().insertWithOutbox(LocationRow("example", 51.5, -0.1, 123))
                first.durableJobs().insert(sampleDurableJob("encrypted-job"))
            }
            finally { first.close() }
            val path = context.getDatabasePath(name)
            val header = ByteArray(16)
            java.io.DataInputStream(path.inputStream()).use { it.readFully(header) }
            assertFalse(header.contentEquals("SQLite format 3\u0000".toByteArray()))
            val digest = MessageDigest.getInstance("SHA-256").digest(path.readBytes())
            val wrong = open(ByteArray(32) { 42 })
            try {
                var failed = false
                try { wrong.locations().observeLocations().first() } catch (_: Exception) { failed = true }
                assertTrue("A wrong key must not open the database", failed)
            } finally { wrong.close() }
            assertArrayEquals(digest, MessageDigest.getInstance("SHA-256").digest(path.readBytes()))
            val reopened = open(key)
            try {
                assertEquals("example", reopened.locations().pending().single().location.id)
                assertArrayEquals(byteArrayOf(1, 2), reopened.durableJobs().get("encrypted-job")!!.payload)
            }
            finally { reopened.close() }
        } finally { context.deleteDatabase(name) }
    }
}
