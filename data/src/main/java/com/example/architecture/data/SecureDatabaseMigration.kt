package com.example.architecture.data

import android.content.Context
import android.database.Cursor
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.AppResult
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

internal data class PreparedSecureDatabase(val name: String, val key: ByteArray)
internal enum class MigrationCheckpoint { COPY_SYNCED, RENAMED, MARKER_SYNCED, LEGACY_MAIN_REMOVED, FRESH_COPY_SYNCED, FRESH_RENAMED, READY_WRITTEN }

/** SQLCipher accepts x'...' as a raw 256-bit key, avoiding password stretching for random keys. */
internal fun sqlCipherPassword(key: ByteArray): ByteArray {
    require(key.size == 32)
    val digits = "0123456789abcdef".toByteArray(StandardCharsets.US_ASCII)
    val result = ByteArray(67)
    result[0] = 'x'.code.toByte(); result[1] = '\''.code.toByte(); result[66] = '\''.code.toByte()
    for (index in key.indices) {
        val value = key[index].toInt() and 0xff
        result[2 + index * 2] = digits[value ushr 4]
        result[3 + index * 2] = digits[value and 15]
    }
    return result
}

/** Copies the complete legacy database before removing it. No caller receives a database during cleanup. */
internal class SecureDatabaseMigration(
    private val context: Context,
    private val vault: SecretVaultPort,
    private val legacyName: String = "locations.db",
    private val secureName: String = "locations-secure.db",
    private val keyName: String = "database-key",
    private val checkpoint: (MigrationCheckpoint) -> Unit = {},
) {
    private val pendingName = "$secureName.pending"
    private val legacy = context.getDatabasePath(legacyName)
    private val secure = context.getDatabasePath(secureName)
    private val pending = context.getDatabasePath(pendingName)
    private val marker = File(context.noBackupFilesDir, "$secureName.cleanup")
    private val lock = File(context.noBackupFilesDir, "$secureName.migration.lock")
    private val noDeleteOnCorruption = DatabaseErrorHandler { _, _ -> }

    init {
        require(listOf(legacyName, secureName).all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,100}")) })
        require(legacyName != secureName)
    }

    suspend fun prepare(): PreparedSecureDatabase = withContext(Dispatchers.IO) {
        processMutex.withLock {
            ensureDirectory(legacy.parentFile ?: throw IOException("Missing database directory"))
            ensureDirectory(context.noBackupFilesDir)
            RandomAccessFile(lock, "rw").use { file ->
                file.channel.lock().use {
                    NativeCipher.ensureLoaded()
                    val material = loadKey()
                    val key = material.key
                    try {
                        when (material.state) {
                            KeyState.READY -> {
                                if (!secure.isFile) throw IOException("Initialized encrypted database is missing")
                                prepareFiles(key)
                            }
                            KeyState.MIGRATING -> {
                                if (!legacy.isFile && !secure.isFile) throw IOException("Both migration source and encrypted database are missing")
                                prepareFiles(key)
                                if (!secure.isFile) throw IOException("Encrypted migration did not produce a database")
                                initializeRoom(secureName, key)
                                syncFile(secure)
                                syncDirectory(secure.parentFile!!)
                                storeKeyState(key, KeyState.READY)
                                checkpoint(MigrationCheckpoint.READY_WRITTEN)
                            }
                            KeyState.FRESH -> {
                                prepareFresh(key)
                                storeKeyState(key, KeyState.READY)
                                checkpoint(MigrationCheckpoint.READY_WRITTEN)
                            }
                        }
                        PreparedSecureDatabase(secureName, key)
                    } catch (failure: Throwable) {
                        key.fill(0)
                        throw failure
                    }
                }
            }
        }
    }

    private data class KeyMaterial(val key: ByteArray, val state: KeyState)
    private enum class KeyState(val encoded: Byte) { FRESH(1), MIGRATING(2), READY(3) }

    private suspend fun loadKey(): KeyMaterial {
        val stored = when (val result = vault.read(keyName)) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> throw IOException("Database key is unavailable")
        }
        if (stored != null) {
            try {
                if (stored.size != KEY_BYTES + 2 || stored[0] != KEY_FORMAT) throw IOException("Invalid database key record")
                val state = KeyState.entries.firstOrNull { it.encoded == stored[1] } ?: throw IOException("Invalid database key state")
                return KeyMaterial(stored.copyOfRange(2, stored.size), state)
            } finally { stored.fill(0) }
        }
        if (secure.exists() || secureSidecars().any(File::exists) || markerExists() || pending.exists() || pendingSidecars().any(File::exists)) {
            throw IOException("Database key is missing for existing encrypted data")
        }
        if (legacy.exists() && !legacy.isFile) throw IOException("Invalid legacy database path")
        if (!legacy.exists() && legacySidecars().any(File::exists)) throw IOException("Legacy database has orphaned journal files")
        val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val state = if (legacy.isFile) KeyState.MIGRATING else KeyState.FRESH
        try { storeKeyState(key, state) } catch (failure: Throwable) { key.fill(0); throw failure }
        return KeyMaterial(key, state)
    }

    private suspend fun storeKeyState(key: ByteArray, state: KeyState) {
        val encoded = byteArrayOf(KEY_FORMAT, state.encoded) + key
        var persisted: ByteArray? = null
        try {
            if (vault.write(keyName, encoded) is AppResult.Failure) throw IOException("Could not persist database key")
            persisted = when (val result = vault.read(keyName)) {
                is AppResult.Success -> result.value
                is AppResult.Failure -> null
            }
            if (persisted == null || !MessageDigest.isEqual(encoded, persisted)) throw IOException("Database key verification failed")
        } finally { encoded.fill(0); persisted?.fill(0) }
    }

    private fun prepareFresh(key: ByteArray) {
        if (legacy.exists() || legacySidecars().any(File::exists) || markerExists()) throw IOException("Unexpected legacy data during initialization")
        if (!secure.exists() && secureSidecars().any(File::exists)) throw IOException("Encrypted database has orphaned journal files")
        if (secure.exists() && pending.exists()) throw IOException("Conflicting fresh encrypted databases")
        if (!secure.exists()) {
            if (!pending.exists()) {
                if (pendingSidecars().any(File::exists)) throw IOException("Fresh database has orphaned journal files")
                initializeRoom(pendingName, key)
            }
            prepareFreshCandidate(pendingName, pending, key)
            discardEmptyPendingJournals()
            syncFile(pending)
            checkpoint(MigrationCheckpoint.FRESH_COPY_SYNCED)
            if (secure.exists()) throw IOException("Encrypted database appeared during initialization")
            Os.rename(pending.absolutePath, secure.absolutePath)
            syncDirectory(secure.parentFile!!)
            checkpoint(MigrationCheckpoint.FRESH_RENAMED)
        }
        prepareFreshCandidate(secureName, secure, key)
        syncFile(secure)
        syncDirectory(secure.parentFile!!)
    }

    private fun initializeRoom(name: String, key: ByteArray) {
        val room = Room.databaseBuilder(context.applicationContext, LocationDatabase::class.java, name)
            .openHelperFactory(SupportOpenHelperFactory(sqlCipherPassword(key)))
            .addMigrations(LocationDatabase.MIGRATION_1_2, LocationDatabase.MIGRATION_2_3, LocationDatabase.MIGRATION_3_4)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        try { room.openHelper.writableDatabase } finally { room.close() }
    }

    private fun prepareFreshCandidate(name: String, file: File, key: ByteArray) {
        // A previous app version may have been interrupted during fresh initialization.
        // Validate emptiness before allowing Room to upgrade that candidate in place.
        verifyFresh(file, key, allowOlder = true)
        initializeRoom(name, key)
        verifyFresh(file, key, allowOlder = false)
    }

    private fun verifyFresh(file: File, key: ByteArray, allowOlder: Boolean) {
        openRaw(file, key, create = false).use { db ->
            requireEncryptedHeader(file)
            requireIntegrity(db, "main")
            val version = scalarLong(db, "PRAGMA user_version")
            if (version !in 1..LOCATION_DATABASE_VERSION.toLong() || (!allowOlder && version != LOCATION_DATABASE_VERSION.toLong())) throw IOException("Incomplete fresh database")
            val tables = mutableSetOf<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", emptyArray<String>()).use { cursor ->
                while (cursor.moveToNext()) tables += cursor.getString(0)
            }
            val required = if (version >= 3) setOf("locations", "outbox", "durable_jobs", "room_master_table") else setOf("locations", "outbox", "room_master_table")
            if (!tables.containsAll(required) || tables.any { it !in required && it != "android_metadata" }) throw IOException("Unexpected fresh database schema")
            if (scalarLong(db, "SELECT COUNT(*) FROM locations") != 0L || scalarLong(db, "SELECT COUNT(*) FROM outbox") != 0L || (version >= 3 && scalarLong(db, "SELECT COUNT(*) FROM durable_jobs") != 0L)) throw IOException("Fresh database unexpectedly contains records")
            if (scalarLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type IN ('trigger', 'view') AND name NOT LIKE 'sqlite_%'") != 0L) throw IOException("Unexpected fresh database objects")
        }
    }

    private fun discardEmptyPendingJournals() {
        for (file in pendingSidecars()) {
            if (file.exists() && (!file.isFile || file.length() != 0L || !file.delete())) throw IOException("Fresh encrypted database has a non-empty journal")
        }
    }

    private fun prepareFiles(key: ByteArray) {
        recoverIncompleteMarker(key)
        if (!secure.exists() && secureSidecars().any(File::exists)) throw IOException("Encrypted database has orphaned journal files")
        val markerPresent = markerExists()
        if (markerPresent && !secure.isFile) throw IOException("Encrypted database is missing during cleanup")
        if (!legacy.exists() && legacySidecars().any(File::exists) && !markerPresent) {
            throw IOException("Legacy database has orphaned journal files")
        }
        if (!legacy.exists() && pending.exists()) {
            throw IOException("An incomplete encrypted database has no legacy source")
        }
        if (legacy.exists() && !legacy.isFile) throw IOException("Invalid legacy database path")
        if (secure.exists() && !secure.isFile) throw IOException("Invalid encrypted database path")

        if (markerPresent) {
            val expected = readMarker()
            val actual = verifyEncrypted(secure, key)
            if (!MessageDigest.isEqual(expected, actual)) throw IOException("Encrypted database changed during cleanup")
            if (legacy.exists()) compareDatabases(secure, legacy, key)
            removeLegacy()
            finishCleanup()
            return
        }

        if (legacy.exists() && !secure.exists()) {
            validateLegacy()
            removePending()
            exportToPending(key)
            if (pendingSidecars().any(File::exists)) throw IOException("Encrypted copy has uncheckpointed journal files")
            syncFile(pending)
            checkpoint(MigrationCheckpoint.COPY_SYNCED)
            if (secure.exists()) throw IOException("Encrypted database appeared during migration")
            Os.rename(pending.absolutePath, secure.absolutePath)
            syncDirectory(secure.parentFile!!)
            checkpoint(MigrationCheckpoint.RENAMED)
        }

        if (secure.exists()) {
            if (legacy.exists()) {
                val digest = compareDatabases(secure, legacy, key)
                writeMarker(digest)
                checkpoint(MigrationCheckpoint.MARKER_SYNCED)
                val current = compareDatabases(secure, legacy, key)
                if (!MessageDigest.isEqual(digest, current)) throw IOException("Database changed before legacy cleanup")
                removeLegacy()
                finishCleanup()
            } else validateEncryptedOpen(secure, key)
        }
    }

    private fun validateEncryptedOpen(file: File, key: ByteArray) {
        openRaw(file, key, create = false).use { db ->
            requireEncryptedHeader(file)
            val version = scalarLong(db, "PRAGMA user_version")
            if (version !in 1..SCHEMA_VERSION) throw IOException("Unsupported encrypted database version")
            scalarLong(db, "SELECT COUNT(*) FROM sqlite_master")
        }
    }

    private fun validateLegacy() {
        openRaw(legacy, byteArrayOf(), create = false).use { db ->
            val version = scalarLong(db, "PRAGMA user_version")
            if (version !in 1..SCHEMA_VERSION) throw IOException("Unsupported legacy database version")
            requireIntegrity(db, "main")
        }
    }

    private fun exportToPending(key: ByteArray) {
        openRaw(pending, key, create = true).use { db ->
            db.rawQuery("PRAGMA journal_mode = DELETE", emptyArray<String>()).use { cursor ->
                if (!cursor.moveToFirst() || !cursor.getString(0).equals("delete", ignoreCase = true)) throw IOException("Cannot set safe migration journal mode")
            }
            db.execSQL("PRAGMA synchronous = FULL")
            db.execSQL("ATTACH DATABASE ? AS legacy KEY ''", arrayOf(legacy.absolutePath))
            try {
                db.beginTransactionNonExclusive()
                try {
                    requireIntegrity(db, "legacy")
                    val version = scalarLong(db, "PRAGMA legacy.user_version")
                    if (version !in 1..SCHEMA_VERSION) throw IOException("Unsupported legacy database version")
                    db.rawQuery("SELECT sqlcipher_export('main', 'legacy')", emptyArray<String>()).use { it.moveToFirst() }
                    db.execSQL("PRAGMA main.user_version = $version")
                    requireIntegrity(db, "main")
                    if (!MessageDigest.isEqual(fingerprint(db, "legacy", key), fingerprint(db, "main", key))) {
                        throw IOException("Encrypted copy does not match legacy database")
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            } finally { db.execSQL("DETACH DATABASE legacy") }
        }
        requireEncryptedHeader(pending)
    }

    private fun compareDatabases(encrypted: File, plaintext: File, key: ByteArray): ByteArray =
        openRaw(encrypted, key, create = false).use { db ->
            requireEncryptedHeader(encrypted)
            db.execSQL("ATTACH DATABASE ? AS legacy KEY ''", arrayOf(plaintext.absolutePath))
            try {
                db.beginTransactionNonExclusive()
                try {
                    requireIntegrity(db, "legacy")
                    requireIntegrity(db, "main")
                    val source = fingerprint(db, "legacy", key)
                    val destination = fingerprint(db, "main", key)
                    if (!MessageDigest.isEqual(source, destination)) throw IOException("Encrypted database differs from legacy database")
                    db.setTransactionSuccessful()
                    destination
                } finally { db.endTransaction() }
            } finally { db.execSQL("DETACH DATABASE legacy") }
        }

    private fun verifyEncrypted(encrypted: File, key: ByteArray): ByteArray =
        openRaw(encrypted, key, create = false).use { db ->
            requireEncryptedHeader(encrypted)
            requireIntegrity(db, "main")
            fingerprint(db, "main", key)
        }

    private fun openRaw(file: File, key: ByteArray, create: Boolean): SQLiteDatabase {
        if (!create && !file.isFile) throw IOException("Database file is unavailable")
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or
            (if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0)
        val password = if (key.isEmpty()) key else sqlCipherPassword(key)
        return SQLiteDatabase.openDatabase(file.absolutePath, password, null, flags, noDeleteOnCorruption, null)
    }

    private fun requireIntegrity(db: SQLiteDatabase, schema: String) {
        db.rawQuery("PRAGMA $schema.integrity_check", emptyArray<String>()).use { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(0) != "ok" || cursor.moveToNext()) throw IOException("Database integrity check failed")
        }
        db.rawQuery("PRAGMA $schema.foreign_key_check", emptyArray<String>()).use { cursor ->
            if (cursor.moveToFirst()) throw IOException("Database foreign-key check failed")
        }
    }

    /** A keyed digest covers schema, user version, and every stored value in each table. */
    private fun fingerprint(db: SQLiteDatabase, schema: String, key: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val sink = object : OutputStream() {
            override fun write(value: Int) { mac.update(value.toByte()) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { mac.update(bytes, offset, length) }
        }
        DataOutputStream(sink).use { out ->
            out.writeLong(scalarLong(db, "PRAGMA $schema.user_version"))
            writeQuery(db, "SELECT type, name, tbl_name, sql FROM $schema.sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name", out)
            val tables = mutableListOf<String>()
            db.rawQuery("SELECT name FROM $schema.sqlite_master WHERE type = 'table' AND (name NOT LIKE 'sqlite_%' OR name = 'sqlite_sequence') ORDER BY name", emptyArray<String>()).use { cursor ->
                while (cursor.moveToNext()) tables += cursor.getString(0)
            }
            out.writeInt(tables.size)
            for (table in tables) {
                writeBytes(out, table.toByteArray(StandardCharsets.UTF_8))
                val identifier = "\"${table.replace("\"", "\"\"")}\""
                val columns = db.rawQuery("SELECT * FROM $schema.$identifier LIMIT 0", emptyArray<String>()).use { it.columnCount }
                if (columns <= 0) throw IOException("Invalid database table")
                val order = (1..columns).joinToString(",")
                writeQuery(db, "SELECT * FROM $schema.$identifier ORDER BY $order", out)
            }
        }
        return mac.doFinal()
    }

    private fun writeQuery(db: SQLiteDatabase, query: String, out: DataOutputStream) {
        db.rawQuery(query, emptyArray<String>()).use { cursor ->
            out.writeInt(cursor.columnCount)
            while (cursor.moveToNext()) {
                out.writeByte(1)
                for (index in 0 until cursor.columnCount) {
                    when (val type = cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> out.writeByte(type)
                        Cursor.FIELD_TYPE_INTEGER -> { out.writeByte(type); out.writeLong(cursor.getLong(index)) }
                        Cursor.FIELD_TYPE_FLOAT -> { out.writeByte(type); out.writeLong(java.lang.Double.doubleToLongBits(cursor.getDouble(index))) }
                        Cursor.FIELD_TYPE_STRING -> { out.writeByte(type); writeBytes(out, cursor.getString(index).toByteArray(StandardCharsets.UTF_8)) }
                        Cursor.FIELD_TYPE_BLOB -> { out.writeByte(type); writeBytes(out, cursor.getBlob(index)) }
                        else -> throw IOException("Unsupported database value")
                    }
                }
            }
            out.writeByte(0)
        }
    }

    private fun scalarLong(db: SQLiteDatabase, query: String): Long = db.rawQuery(query, emptyArray<String>()).use {
        if (!it.moveToFirst()) throw IOException("Missing database metadata")
        it.getLong(0)
    }
    private fun writeBytes(out: DataOutputStream, bytes: ByteArray) { out.writeInt(bytes.size); out.write(bytes) }
    private fun requireEncryptedHeader(file: File) {
        val header = ByteArray(16)
        RandomAccessFile(file, "r").use { it.readFully(header) }
        if (header.contentEquals("SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII))) throw IOException("Database is not encrypted")
    }
    private fun writeMarker(digest: ByteArray) {
        val atomic = AtomicFile(marker)
        val output = atomic.startWrite()
        try { output.write(MARKER_MAGIC); output.write(digest); atomic.finishWrite(output) }
        catch (e: Exception) { atomic.failWrite(output); throw e }
        syncDirectory(marker.parentFile!!)
    }
    private fun readMarker(): ByteArray {
        val bytes = AtomicFile(marker).openRead().use {
            if (it.channel.size() != (MARKER_MAGIC.size + 32).toLong()) throw IOException("Invalid database cleanup marker")
            it.readBytes()
        }
        if (bytes.size != MARKER_MAGIC.size + 32 || !bytes.copyOfRange(0, MARKER_MAGIC.size).contentEquals(MARKER_MAGIC)) throw IOException("Invalid database cleanup marker")
        return bytes.copyOfRange(MARKER_MAGIC.size, bytes.size)
    }
    private fun recoverIncompleteMarker(key: ByteArray) {
        val backup = File("${marker.path}.bak")
        val unfinished = File("${marker.path}.new")
        if (!marker.exists() && !backup.exists() && unfinished.exists()) {
            if (!legacy.isFile || !secure.isFile) throw IOException("Incomplete database cleanup marker")
            compareDatabases(secure, legacy, key)
            if (!unfinished.delete()) throw IOException("Could not remove incomplete cleanup marker")
            syncDirectory(marker.parentFile!!)
        }
    }
    private fun markerExists() = marker.exists() || File("${marker.path}.bak").exists() || File("${marker.path}.new").exists()
    private fun secureSidecars() = listOf(File("${secure.path}-wal"), File("${secure.path}-shm"), File("${secure.path}-journal"))
    private fun legacySidecars() = listOf(File("${legacy.path}-wal"), File("${legacy.path}-shm"), File("${legacy.path}-journal"))
    private fun removeLegacy() {
        if (legacy.exists() && !legacy.delete()) throw IOException("Could not remove legacy database")
        checkpoint(MigrationCheckpoint.LEGACY_MAIN_REMOVED)
        for (file in legacySidecars()) if (file.exists() && !file.delete()) throw IOException("Could not remove legacy journal")
        syncDirectory(legacy.parentFile!!)
    }
    private fun finishCleanup() {
        AtomicFile(marker).delete()
        if (markerExists()) throw IOException("Could not remove database cleanup marker")
        syncDirectory(marker.parentFile!!)
    }
    private fun pendingSidecars() = listOf(File("${pending.path}-wal"), File("${pending.path}-shm"), File("${pending.path}-journal"))
    private fun removePending() {
        val files = listOf(pending) + pendingSidecars()
        for (file in files) if (file.exists() && (!file.isFile || !file.delete())) throw IOException("Could not remove incomplete encrypted copy")
    }
    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create database directory")
    }
    private fun syncFile(file: File) { RandomAccessFile(file, "rw").use { it.fd.sync() } }
    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
    private object NativeCipher { init { System.loadLibrary("sqlcipher") }; fun ensureLoaded() = Unit }
    companion object {
        private val processMutex = Mutex()
        private const val KEY_BYTES = 32
        private val SCHEMA_VERSION = LOCATION_DATABASE_VERSION.toLong()
        private const val KEY_FORMAT: Byte = 1
        private val MARKER_MAGIC = byteArrayOf(0x43, 0x44, 0x42, 0x01)
    }
}
