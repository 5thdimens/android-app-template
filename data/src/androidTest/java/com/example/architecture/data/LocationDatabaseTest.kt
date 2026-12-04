package com.example.architecture.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocationDatabaseTest {
    private lateinit var db: LocationDatabase
    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, LocationDatabase::class.java).build()
    }
    @After fun tearDown() { db.close() }
    @Test fun locationAndOutboxAreStoredAndStateIsObservable() = runBlocking {
        val dao = db.locations()
        val location = LocationRow("sample", 51.5, -0.1, 123L)
        dao.insertWithOutbox(location)
        assertEquals(listOf(location), dao.observeLocations().first())
        assertEquals("QUEUED", dao.pending().single().outbox.state)
        dao.update("sample", "SUCCEEDED", 1)
        assertEquals("SUCCEEDED", dao.observeOutbox().first().single().state)
        assertEquals(emptyList<PendingLocation>(), dao.pending())
    }
    @Test fun migrationPreservesVersionOneLocationsAndOutbox() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-1-2-test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val old = SQLiteDatabase.openOrCreateDatabase(path, null)
        old.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL)")
        old.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        old.execSQL("INSERT INTO locations VALUES ('old', 51.5, -0.1, 123)")
        old.execSQL("INSERT INTO outbox VALUES ('old', 'QUEUED', 0)")
        old.version = 1
        old.close()
        val migrated = Room.databaseBuilder(context, LocationDatabase::class.java, name).addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4).build()
        try {
            assertEquals("MANUAL", migrated.locations().observeLocations().first().single().source)
            assertEquals("old", migrated.locations().pending().single().location.id)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun migrationPreservesVersionTwoRecordsAndAddsJobTable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-2-3-test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val old = SQLiteDatabase.openOrCreateDatabase(path, null)
        old.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'MANUAL')")
        old.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        old.execSQL("INSERT INTO locations VALUES ('v2', 1.0, 2.0, 123, 'DEMO')")
        old.execSQL("INSERT INTO outbox VALUES ('v2', 'RETRYING', 2)")
        old.version = 2
        old.close()
        val migrated = Room.databaseBuilder(context, LocationDatabase::class.java, name).addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4).build()
        try {
            assertEquals("DEMO", migrated.locations().observeLocations().first().single().source)
            assertEquals(2, migrated.locations().observeOutbox().first().single().attempts)
            assertEquals(emptyList<DurableJobRow>(), migrated.durableJobs().observeAll().first())
        } finally { migrated.close(); context.deleteDatabase(name) }
    }

    @Test fun migrationFromVersionThreePreservesPendingJobOrder() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-3-4-test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val old = SQLiteDatabase.openOrCreateDatabase(path, null)
        old.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'MANUAL')")
        old.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        old.execSQL("CREATE TABLE durable_jobs (id TEXT NOT NULL PRIMARY KEY, type TEXT NOT NULL, payload BLOB NOT NULL, uniqueName TEXT, uniquenessPolicy TEXT NOT NULL, network TEXT NOT NULL, requiresCharging INTEGER NOT NULL, requiresBatteryNotLow INTEGER NOT NULL, retryStrategy TEXT NOT NULL, initialDelayMillis INTEGER NOT NULL, maxAttempts INTEGER NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, enqueuedAtMillis INTEGER NOT NULL, notBeforeMillis INTEGER NOT NULL, runToken TEXT, lastErrorCode TEXT)")
        old.execSQL("CREATE INDEX index_durable_jobs_state_notBeforeMillis ON durable_jobs (state, notBeforeMillis)")
        for (id in listOf("first", "second", "third")) {
            old.execSQL("INSERT INTO durable_jobs VALUES (?, 'SAMPLE', X'01', 'chain', 'APPEND', 'NONE', 0, 0, 'EXPONENTIAL_BACKOFF', 30000, 5, 'QUEUED', 0, 100, 100, NULL, NULL)", arrayOf(id))
        }
        old.version = 3
        old.close()
        val migrated = Room.databaseBuilder(context, LocationDatabase::class.java, name)
            .addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4).build()
        try {
            val jobs = migrated.durableJobs()
            assertEquals(null, jobs.get("first")!!.predecessorId)
            assertEquals("first", jobs.get("second")!!.predecessorId)
            assertEquals("second", jobs.get("third")!!.predecessorId)
            assertEquals(listOf("first"), jobs.ready(100).map { it.id })
            assertEquals(1, jobs.claim("first", "token", 100))
            assertEquals(1, jobs.succeed("first", "token"))
            assertEquals(listOf("second"), jobs.ready(100).map { it.id })
        } finally { migrated.close(); context.deleteDatabase(name) }
    }

}
