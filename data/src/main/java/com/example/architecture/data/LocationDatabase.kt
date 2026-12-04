package com.example.architecture.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.example.architecture.security.AndroidSecretVault
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.IOException

@Entity(tableName = "locations")
data class LocationRow(@PrimaryKey val id: String, val latitude: Double, val longitude: Double, val recordedAtMillis: Long, @ColumnInfo(defaultValue = "'MANUAL'") val source: String = "MANUAL")

@Entity(tableName = "outbox", foreignKeys = [ForeignKey(entity = LocationRow::class, parentColumns = ["id"], childColumns = ["locationId"], onDelete = ForeignKey.CASCADE)])
data class OutboxRow(@PrimaryKey val locationId: String, val state: String = "QUEUED", val attempts: Int = 0)

data class PendingLocation(@Embedded val location: LocationRow, @Relation(parentColumn = "id", entityColumn = "locationId") val outbox: OutboxRow)

@Dao
abstract class LocationDao {
    @Insert abstract suspend fun insertLocation(row: LocationRow)
    @Insert abstract suspend fun insertOutbox(row: OutboxRow)
    @Transaction open suspend fun insertWithOutbox(row: LocationRow) { insertLocation(row); insertOutbox(OutboxRow(row.id)) }
    @Query("SELECT * FROM locations ORDER BY recordedAtMillis DESC") abstract fun observeLocations(): Flow<List<LocationRow>>
    @Query("SELECT * FROM outbox ORDER BY rowid DESC") abstract fun observeOutbox(): Flow<List<OutboxRow>>
    @Transaction @Query("SELECT * FROM locations WHERE id IN (SELECT locationId FROM outbox WHERE state IN ('QUEUED', 'RUNNING', 'RETRYING')) ORDER BY recordedAtMillis") abstract suspend fun pending(): List<PendingLocation>
    @Query("UPDATE outbox SET state = :state, attempts = :attempts WHERE locationId = :id") abstract suspend fun update(id: String, state: String, attempts: Int)
}

internal const val LOCATION_DATABASE_VERSION = 4

@Database(entities = [LocationRow::class, OutboxRow::class, DurableJobRow::class], version = LOCATION_DATABASE_VERSION, exportSchema = true)
abstract class LocationDatabase : RoomDatabase() {
    abstract fun locations(): LocationDao
    internal abstract fun durableJobs(): DurableJobDao
    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE locations ADD COLUMN source TEXT NOT NULL DEFAULT 'MANUAL'")
            }
        }
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `durable_jobs` (`id` TEXT NOT NULL, `type` TEXT NOT NULL, `payload` BLOB NOT NULL, `uniqueName` TEXT, `uniquenessPolicy` TEXT NOT NULL, `network` TEXT NOT NULL, `requiresCharging` INTEGER NOT NULL, `requiresBatteryNotLow` INTEGER NOT NULL, `retryStrategy` TEXT NOT NULL, `initialDelayMillis` INTEGER NOT NULL, `maxAttempts` INTEGER NOT NULL, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `enqueuedAtMillis` INTEGER NOT NULL, `notBeforeMillis` INTEGER NOT NULL, `runToken` TEXT, `lastErrorCode` TEXT, PRIMARY KEY(`id`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_durable_jobs_state_notBeforeMillis` ON `durable_jobs` (`state`, `notBeforeMillis`)")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE durable_jobs ADD COLUMN predecessorId TEXT")
                // Version 3 did not expose enqueueing, but preserve ordering for any active rows.
                db.execSQL("UPDATE durable_jobs SET predecessorId = (SELECT p.id FROM durable_jobs AS p WHERE p.uniqueName = durable_jobs.uniqueName AND p.rowid < durable_jobs.rowid AND p.state IN ('QUEUED', 'RUNNING', 'RETRYING') ORDER BY p.rowid DESC LIMIT 1) WHERE uniqueName IS NOT NULL AND state IN ('QUEUED', 'RUNNING', 'RETRYING') AND uniquenessPolicy = 'APPEND'")
            }
        }
        @Volatile private var instance: LocationDatabase? = null
        private val initializationMutex = Mutex()

        suspend fun get(context: Context): LocationDatabase {
            instance?.let { return it }
            return initializationMutex.withLock {
                instance ?: withContext(Dispatchers.IO) {
                    val application = context.applicationContext
                    val prepared = try { SecureDatabaseMigration(application, AndroidSecretVault(application)).prepare() }
                    catch (e: LinkageError) { throw IOException("Encrypted storage engine is unavailable", e) }
                    val password = sqlCipherPassword(prepared.key)
                    var database: LocationDatabase? = null
                    try {
                        database = Room.databaseBuilder(application, LocationDatabase::class.java, prepared.name)
                            .openHelperFactory(SupportOpenHelperFactory(password, null, true))
                            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                            .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build()
                        database.openHelper.writableDatabase
                        instance = database
                        database
                    } catch (failure: Throwable) {
                        database?.close()
                        password.fill(0)
                        throw failure
                    } finally { prepared.key.fill(0) }
                }
            }
        }
    }
}
