package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SessionRecordWiperTest {
    @Test fun clearsRecordsAndOutboxAndCanBeRepeated() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = LocationDatabase.get(context)
        val dao = database.locations()
        val id = UUID.randomUUID().toString()
        dao.insertWithOutbox(LocationRow(id, 10.0, 20.0, 100L))
        database.durableJobs().insert(sampleDurableJob("wipe-$id"))
        assertTrue(dao.observeLocations().first().any { it.id == id })
        val wiper = SessionRecordWiper(context)
        assertTrue(wiper.clear() is AppResult.Success)
        assertTrue(dao.observeLocations().first().isEmpty())
        assertTrue(dao.observeOutbox().first().isEmpty())
        assertTrue(database.durableJobs().observeAll().first().isEmpty())
        assertTrue(wiper.clear() is AppResult.Success)
        assertTrue(dao.observeLocations().first().isEmpty())
    }
    @Test fun refusesToClearKnownRecordsWhenLegacyTableIsUnmanaged() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = LocationDatabase.get(context)
        val dao = database.locations()
        val id = UUID.randomUUID().toString()
        dao.insertWithOutbox(LocationRow(id, 1.0, 2.0, 101L))
        val connection = database.openHelper.writableDatabase
        connection.execSQL("CREATE TABLE legacy_private (value TEXT NOT NULL)")
        connection.execSQL("INSERT INTO legacy_private VALUES ('preserve')")
        try {
            assertTrue(SessionRecordWiper(context).clear() is AppResult.Failure)
            assertTrue(dao.observeLocations().first().any { it.id == id })
            assertTrue(dao.observeOutbox().first().any { it.locationId == id })
            connection.query("SELECT COUNT(*) FROM legacy_private").use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(1, cursor.getInt(0))
            }
        } finally {
            connection.execSQL("DROP TABLE legacy_private")
            assertTrue(SessionRecordWiper(context).clear() is AppResult.Success)
        }
    }

}
