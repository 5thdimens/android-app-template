package com.example.architecture.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.AppResult
import com.example.architecture.foundation.AppError
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecureDatabaseMigrationTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val legacyName = "migration-source.db"
    private val secureName = "migration-secure.db"
    private lateinit var vault: MemoryVault
    private val legacy get() = context.getDatabasePath(legacyName)
    private val secure get() = context.getDatabasePath(secureName)
    private val pending get() = context.getDatabasePath("$secureName.pending")
    private val marker get() = File(context.noBackupFilesDir, "$secureName.cleanup")

    @Before fun setUp() { clean(); vault = MemoryVault() }
    @After fun tearDown() { clean() }

    @Test fun migratesVersionTwoAndPreservesRowsOutboxAndAdditionalTable() = runBlocking {
        createVersionTwo()
        val prepared = migration().prepare()
        assertEquals(secureName, prepared.name)
        assertFalse(legacy.exists())
        assertTrue(secure.exists())
        assertFalse(pending.exists())
        assertFalse(marker.exists())
        assertEncryptedHeader(secure)
        val room = encryptedRoom(prepared.key)
        try {
            assertEquals(listOf("sample"), room.locations().observeLocations().first().map { it.id })
            assertEquals("QUEUED", room.locations().pending().single().outbox.state)
            room.openHelper.readableDatabase.query("SELECT value FROM extra_records").use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals("preserved", cursor.getString(0))
            }
        } finally { room.close() }
    }

    @Test fun migratesVersionOneThenAppliesRoomMigration() = runBlocking {
        createVersionOne()
        val prepared = migration().prepare()
        assertFalse(legacy.exists())
        val room = encryptedRoom(prepared.key)
        try {
            assertEquals("MANUAL", room.locations().observeLocations().first().single().source)
            assertEquals("old", room.locations().pending().single().location.id)
        } finally { room.close() }
    }

    @Test fun resumesAfterRenameOrPartialLegacyDeletion() = runBlocking {
        for (stage in listOf(MigrationCheckpoint.COPY_SYNCED, MigrationCheckpoint.RENAMED, MigrationCheckpoint.MARKER_SYNCED, MigrationCheckpoint.LEGACY_MAIN_REMOVED, MigrationCheckpoint.READY_WRITTEN)) {
            clean(); vault = MemoryVault(); createVersionTwo()
            var interrupted = false
            try { migration { if (it == stage) throw IOExceptionForTest() }.prepare() }
            catch (_: IOExceptionForTest) { interrupted = true }
            assertTrue("Expected interruption at $stage", interrupted)
            if (stage == MigrationCheckpoint.COPY_SYNCED) {
                assertTrue("Both the source and temporary copy must survive interruption", legacy.exists() && pending.exists())
            } else assertTrue("Encrypted copy must survive interruption", secure.exists())
            val prepared = migration().prepare()
            assertFalse(legacy.exists())
            val room = encryptedRoom(prepared.key)
            try { assertEquals("sample", room.locations().pending().single().location.id) }
            finally { room.close() }
        }
    }

    @Test fun wrongKeyAndOrphanCopyFailWithoutRemovingFiles() = runBlocking {
        createVersionTwo()
        try { migration { if (it == MigrationCheckpoint.RENAMED) throw IOExceptionForTest() }.prepare() }
        catch (_: IOExceptionForTest) { }
        val sourceDigest = MessageDigest.getInstance("SHA-256").digest(legacy.readBytes())
        val encryptedDigest = MessageDigest.getInstance("SHA-256").digest(secure.readBytes())
        vault.secret = vault.secret!!.copyOf().apply { fill(42, 2, size) }
        var failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed)
        assertArrayEquals(sourceDigest, MessageDigest.getInstance("SHA-256").digest(legacy.readBytes()))
        assertArrayEquals(encryptedDigest, MessageDigest.getInstance("SHA-256").digest(secure.readBytes()))
        clean(); vault = MemoryVault()
        pending.parentFile?.mkdirs(); pending.writeBytes(byteArrayOf(1, 2, 3))
        failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed)
        assertTrue(pending.exists())
    }

    @Test fun incompleteCleanupMarkerIsRecoveredOnlyWithMatchingCopies() = runBlocking {
        createVersionTwo()
        try { migration { if (it == MigrationCheckpoint.RENAMED) throw IOExceptionForTest() }.prepare() }
        catch (_: IOExceptionForTest) { }
        val unfinished = File("${marker.path}.new")
        unfinished.writeBytes(byteArrayOf(1, 2, 3))
        val prepared = migration().prepare()
        assertFalse(unfinished.exists())
        assertFalse(legacy.exists())
        val room = encryptedRoom(prepared.key)
        try { assertEquals("sample", room.locations().pending().single().location.id) }
        finally { room.close() }
    }

    @Test fun corruptSourceAndOrphanedEncryptedJournalArePreserved() = runBlocking {
        legacy.parentFile?.mkdirs()
        legacy.writeBytes("not a database".toByteArray())
        pending.writeBytes(byteArrayOf(9, 8, 7))
        val original = legacy.readBytes()
        val temporary = pending.readBytes()
        var failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed)
        assertArrayEquals(original, legacy.readBytes())
        assertArrayEquals(temporary, pending.readBytes())
        clean(); vault = MemoryVault()
        val orphan = File("${secure.path}-wal")
        orphan.parentFile?.mkdirs()
        orphan.writeBytes(byteArrayOf(4, 5, 6))
        failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed)
        assertTrue(orphan.exists())
    }

    @Test fun databaseKeySurvivesVaultRecreation() = runBlocking {
        val realVault = com.example.architecture.security.AndroidSecretVault(context)
        assertTrue(realVault.remove("test-db-key") is AppResult.Success)
        try {
            createVersionTwo()
            val first = SecureDatabaseMigration(context, realVault, legacyName, secureName, "test-db-key").prepare()
            val reopened = SecureDatabaseMigration(context, com.example.architecture.security.AndroidSecretVault(context), legacyName, secureName, "test-db-key").prepare()
            assertArrayEquals(first.key, reopened.key)
            val room = encryptedRoom(reopened.key)
            try { assertEquals("sample", room.locations().pending().single().location.id) }
            finally { room.close() }
        } finally { realVault.remove("test-db-key") }
    }

    @Test fun freshInstallRecoversInitializationAndDoesNotRecreateMissingDatabase() = runBlocking {
        for (stage in listOf(MigrationCheckpoint.FRESH_COPY_SYNCED, MigrationCheckpoint.FRESH_RENAMED, MigrationCheckpoint.READY_WRITTEN)) {
            clean(); vault = MemoryVault()
            var interrupted = false
            try { migration { if (it == stage) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { interrupted = true }
            assertTrue("Expected interruption at $stage", interrupted)
            val prepared = migration().prepare()
            val room = encryptedRoom(prepared.key)
            try { room.locations().insertWithOutbox(LocationRow("fresh", 51.5, -0.1, 123)) }
            finally { room.close() }
            context.deleteDatabase(secureName)
            var failed = false
            try { migration().prepare() } catch (_: Exception) { failed = true }
            assertTrue("A missing initialized database must not be silently recreated", failed)
            assertFalse(secure.exists())
        }
    }

    @Test fun resumesOldVersionFreshInitializationAfterUpgrade() = runBlocking {
        for (stage in listOf(MigrationCheckpoint.FRESH_COPY_SYNCED, MigrationCheckpoint.FRESH_RENAMED)) {
            clean(); vault = MemoryVault()
            try { migration { if (it == stage) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
            val candidate = if (stage == MigrationCheckpoint.FRESH_COPY_SYNCED) pending else secure
            assertTrue(candidate.exists())
            val key = vault.secret!!.copyOfRange(2, 34)
            try {
                val flags = net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE or net.zetetic.database.sqlcipher.SQLiteDatabase.NO_LOCALIZED_COLLATORS
                net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(candidate.path, sqlCipherPassword(key), null, flags, net.zetetic.database.DatabaseErrorHandler { _, _ -> }, null).use { db ->
                    db.execSQL("DROP TABLE durable_jobs")
                    db.execSQL("UPDATE room_master_table SET identity_hash = 'cc98b81c0b6011315b27be4d54b37213' WHERE id = 42")
                    db.execSQL("PRAGMA user_version = 2")
                }
                val prepared = migration().prepare()
                val room = encryptedRoom(prepared.key)
                try {
                    assertTrue(room.locations().observeLocations().first().isEmpty())
                    assertTrue(room.durableJobs().observeAll().first().isEmpty())
                } finally { room.close(); prepared.key.fill(0) }
            } finally { key.fill(0) }
        }
    }

    @Test fun resumesVersionThreeFreshInitializationAfterUpgrade() = runBlocking {
        for (stage in listOf(MigrationCheckpoint.FRESH_COPY_SYNCED, MigrationCheckpoint.FRESH_RENAMED)) {
            clean(); vault = MemoryVault()
            try { migration { if (it == stage) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
            val candidate = if (stage == MigrationCheckpoint.FRESH_COPY_SYNCED) pending else secure
            assertTrue(candidate.exists())
            val key = vault.secret!!.copyOfRange(2, 34)
            try {
                val flags = net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE or net.zetetic.database.sqlcipher.SQLiteDatabase.NO_LOCALIZED_COLLATORS
                net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(candidate.path, sqlCipherPassword(key), null, flags, net.zetetic.database.DatabaseErrorHandler { _, _ -> }, null).use { db ->
                    db.execSQL("DROP TABLE durable_jobs")
                    db.execSQL("CREATE TABLE durable_jobs (id TEXT NOT NULL PRIMARY KEY, type TEXT NOT NULL, payload BLOB NOT NULL, uniqueName TEXT, uniquenessPolicy TEXT NOT NULL, network TEXT NOT NULL, requiresCharging INTEGER NOT NULL, requiresBatteryNotLow INTEGER NOT NULL, retryStrategy TEXT NOT NULL, initialDelayMillis INTEGER NOT NULL, maxAttempts INTEGER NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, enqueuedAtMillis INTEGER NOT NULL, notBeforeMillis INTEGER NOT NULL, runToken TEXT, lastErrorCode TEXT)")
                    db.execSQL("CREATE INDEX index_durable_jobs_state_notBeforeMillis ON durable_jobs (state, notBeforeMillis)")
                    db.execSQL("UPDATE room_master_table SET identity_hash = '1d3118d9519d647b5ebe0c1d3669c957' WHERE id = 42")
                    db.execSQL("PRAGMA user_version = 3")
                }
                val prepared = migration().prepare()
                val room = encryptedRoom(prepared.key)
                try { assertTrue(room.durableJobs().observeAll().first().isEmpty()) }
                finally { room.close(); prepared.key.fill(0) }
            } finally { key.fill(0) }
        }
    }

    @Test fun upgradesExistingEncryptedVersionTwoWithoutLosingRecords() = runBlocking {
        val initial = migration().prepare()
        val room = encryptedRoom(initial.key)
        try { room.locations().insertWithOutbox(LocationRow("encrypted-old", 1.0, 2.0, 123, "DEMO")) }
        finally { room.close() }
        try {
            downgradeToVersionTwo(secure, initial.key)
            val prepared = migration().prepare()
            val upgraded = encryptedRoom(prepared.key)
            try {
                assertEquals("encrypted-old", upgraded.locations().pending().single().location.id)
                assertEquals("DEMO", upgraded.locations().observeLocations().first().single().source)
                assertTrue(upgraded.durableJobs().observeAll().first().isEmpty())
            } finally { upgraded.close(); prepared.key.fill(0) }
        } finally { initial.key.fill(0) }
    }

    @Test fun oldFreshCandidateWithRecordsIsNotUpgradedOrDeleted() = runBlocking {
        try { migration { if (it == MigrationCheckpoint.FRESH_COPY_SYNCED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
        val key = vault.secret!!.copyOfRange(2, 34)
        try {
            downgradeToVersionTwo(pending, key, addRecord = true)
            val before = MessageDigest.getInstance("SHA-256").digest(pending.readBytes())
            var failed = false
            try { migration().prepare() } catch (_: Exception) { failed = true }
            assertTrue(failed)
            assertTrue(pending.exists())
            assertFalse(secure.exists())
            assertArrayEquals(before, MessageDigest.getInstance("SHA-256").digest(pending.readBytes()))
        } finally { key.fill(0) }
    }

    @Test fun changedLegacyOrTamperedCleanupMarkerNeverDeletesEitherCopy() = runBlocking {
        createVersionTwo()
        try { migration { if (it == MigrationCheckpoint.RENAMED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
        SQLiteDatabase.openDatabase(legacy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE outbox SET attempts = 7 WHERE locationId = 'sample'")
        }
        var failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed); assertTrue(legacy.exists()); assertTrue(secure.exists())
        clean(); vault = MemoryVault(); createVersionTwo()
        try { migration { if (it == MigrationCheckpoint.MARKER_SYNCED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
        val original = legacy.readBytes()
        marker.writeBytes(ByteArray(36) { 3 })
        failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed); assertArrayEquals(original, legacy.readBytes()); assertTrue(secure.exists())
    }

    @Test fun legacyChangeAfterMarkerPreventsCleanup() = runBlocking {
        createVersionTwo()
        var failed = false
        try {
            migration { stage ->
                if (stage == MigrationCheckpoint.MARKER_SYNCED) {
                    SQLiteDatabase.openDatabase(legacy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                        db.execSQL("UPDATE outbox SET attempts = 9 WHERE locationId = 'sample'")
                    }
                }
            }.prepare()
        } catch (_: Exception) { failed = true }
        assertTrue("A changed source must abort cleanup", failed)
        assertTrue(legacy.exists()); assertTrue(secure.exists()); assertTrue(marker.exists())
        SQLiteDatabase.openDatabase(legacy.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT attempts FROM outbox WHERE locationId = 'sample'", null).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(9, cursor.getInt(0))
            }
        }
    }

    @Test fun vaultFailureAndMissingKeyLeaveLegacyAndEncryptedFilesUntouched() = runBlocking {
        createVersionTwo()
        vault.failWrites = true
        var failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed); assertTrue(legacy.exists()); assertFalse(secure.exists())
        vault.failWrites = false
        try { migration { if (it == MigrationCheckpoint.RENAMED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
        val source = legacy.readBytes()
        val encrypted = secure.readBytes()
        vault.secret = null
        failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed); assertArrayEquals(source, legacy.readBytes()); assertArrayEquals(encrypted, secure.readBytes())
    }

    @Test fun corruptFreshPendingCopyIsNotDiscarded() = runBlocking {
        try { migration { if (it == MigrationCheckpoint.FRESH_COPY_SYNCED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
        assertTrue(pending.exists())
        pending.writeBytes(byteArrayOf(9, 7, 5, 3))
        var failed = false
        try { migration().prepare() } catch (_: Exception) { failed = true }
        assertTrue(failed); assertArrayEquals(byteArrayOf(9, 7, 5, 3), pending.readBytes()); assertFalse(secure.exists())
    }

    @Test fun concurrentPreparationReturnsOneVerifiedDatabase() = runBlocking {
        createVersionTwo()
        val results = coroutineScope {
            val first = async { migration().prepare() }
            val second = async { migration().prepare() }
            listOf(first.await(), second.await())
        }
        assertArrayEquals(results[0].key, results[1].key)
        assertFalse(legacy.exists())
        val room = encryptedRoom(results[0].key)
        try { assertEquals("sample", room.locations().pending().single().location.id) } finally { room.close() }
    }

    @Test fun copiesCommittedWalBeforeSourceIsClosed() = runBlocking {
        legacy.parentFile?.mkdirs()
        val source = SQLiteDatabase.openOrCreateDatabase(legacy, null)
        assertTrue(source.enableWriteAheadLogging())
        source.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'MANUAL')")
        source.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        source.execSQL("INSERT INTO locations VALUES ('wal', 51.5, -0.1, 123, 'DEMO')")
        source.execSQL("INSERT INTO outbox VALUES ('wal', 'QUEUED', 0)")
        source.version = 2
        assertTrue(File("${legacy.path}-wal").exists())
        try {
            try { migration { if (it == MigrationCheckpoint.COPY_SYNCED) throw IOExceptionForTest() }.prepare() } catch (_: IOExceptionForTest) { }
            assertTrue(legacy.exists()); assertTrue(pending.exists())
        } finally { source.close() }
        val prepared = migration().prepare()
        val room = encryptedRoom(prepared.key)
        try { assertEquals("wal", room.locations().pending().single().location.id) } finally { room.close() }
    }

    private fun migration(hook: (MigrationCheckpoint) -> Unit = {}) =
        SecureDatabaseMigration(context, vault, legacyName, secureName, "test-db-key", hook)

    private fun downgradeToVersionTwo(file: File, key: ByteArray, addRecord: Boolean = false) {
        val flags = net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE or net.zetetic.database.sqlcipher.SQLiteDatabase.NO_LOCALIZED_COLLATORS
        net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(file.path, sqlCipherPassword(key), null, flags, net.zetetic.database.DatabaseErrorHandler { _, _ -> }, null).use { db ->
            db.execSQL("DROP TABLE durable_jobs")
            db.execSQL("UPDATE room_master_table SET identity_hash = 'cc98b81c0b6011315b27be4d54b37213' WHERE id = 42")
            db.execSQL("PRAGMA user_version = 2")
            if (addRecord) db.execSQL("INSERT INTO locations VALUES ('preserve', 1.0, 2.0, 123, 'DEMO')")
        }
    }

    private fun createVersionTwo() {
        legacy.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(legacy, null)
        try {
            db.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'MANUAL')")
            db.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL("INSERT INTO room_master_table VALUES (42, 'cc98b81c0b6011315b27be4d54b37213')")
            db.execSQL("INSERT INTO locations VALUES ('sample', 51.5, -0.1, 123, 'DEMO')")
            db.execSQL("INSERT INTO outbox VALUES ('sample', 'QUEUED', 0)")
            db.execSQL("CREATE TABLE extra_records (id INTEGER NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("INSERT INTO extra_records VALUES (1, 'preserved')")
            db.version = 2
        } finally { db.close() }
    }

    private fun createVersionOne() {
        legacy.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(legacy, null)
        db.execSQL("CREATE TABLE locations (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, recordedAtMillis INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE outbox (locationId TEXT NOT NULL PRIMARY KEY, state TEXT NOT NULL, attempts INTEGER NOT NULL, FOREIGN KEY(locationId) REFERENCES locations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
        db.execSQL("INSERT INTO locations VALUES ('old', 51.5, -0.1, 123)")
        db.execSQL("INSERT INTO outbox VALUES ('old', 'QUEUED', 0)")
        db.version = 1
        db.close()
    }

    private fun encryptedRoom(key: ByteArray) = Room.databaseBuilder(context, LocationDatabase::class.java, secureName)
        .openHelperFactory(SupportOpenHelperFactory(sqlCipherPassword(key))).addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4).build()

    private fun assertEncryptedHeader(file: File) {
        val header = ByteArray(16)
        java.io.DataInputStream(file.inputStream()).use { it.readFully(header) }
        assertFalse(header.contentEquals("SQLite format 3\u0000".toByteArray()))
    }

    private fun clean() {
        context.deleteDatabase(legacyName)
        context.deleteDatabase(secureName)
        context.deleteDatabase("$secureName.pending")
        listOf(marker, File("${marker.path}.bak"), File("${marker.path}.new"), File(context.noBackupFilesDir, "$secureName.migration.lock")).forEach(File::delete)
    }

    private class IOExceptionForTest : java.io.IOException("Simulated interruption")
    private class MemoryVault : SecretVaultPort {
        var secret: ByteArray? = null
        var failWrites = false
        override suspend fun read(name: String): AppResult<ByteArray?> = AppResult.Success(secret?.copyOf())
        override suspend fun write(name: String, value: ByteArray): AppResult<Unit> {
            if (failWrites) return AppResult.Failure(AppError.System("TEST_VAULT_FAILURE"))
            secret = value.copyOf(); return AppResult.Success(Unit)
        }
        override suspend fun remove(name: String): AppResult<Unit> { secret = null; return AppResult.Success(Unit) }
        override suspend fun clear(): AppResult<Unit> { secret = null; return AppResult.Success(Unit) }
    }
}
