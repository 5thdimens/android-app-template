package com.example.architecture.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Persisted before OS scheduling. This table is not yet exposed to general callers. */
@Entity(tableName = "durable_jobs", indices = [Index(value = ["state", "notBeforeMillis"])])
internal data class DurableJobRow(
    @PrimaryKey val id: String,
    val type: String,
    val payload: ByteArray,
    val uniqueName: String?,
    val uniquenessPolicy: String,
    val network: String,
    val requiresCharging: Boolean,
    val requiresBatteryNotLow: Boolean,
    val retryStrategy: String,
    val initialDelayMillis: Long,
    val maxAttempts: Int,
    val state: String,
    val attempts: Int,
    val enqueuedAtMillis: Long,
    val notBeforeMillis: Long,
    val runToken: String?,
    val lastErrorCode: String?,
    val predecessorId: String? = null,
)

/** Conditional updates prevent concurrent claims and stale workers changing a newer attempt. */
@Dao
internal abstract class DurableJobDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) abstract suspend fun insert(job: DurableJobRow)
    @Query("SELECT * FROM durable_jobs WHERE id = :id") abstract suspend fun get(id: String): DurableJobRow?
    @Query("SELECT * FROM durable_jobs ORDER BY enqueuedAtMillis DESC, id DESC") abstract fun observeAll(): Flow<List<DurableJobRow>>
    @Query("SELECT id FROM durable_jobs WHERE state IN ('QUEUED', 'RUNNING', 'RETRYING') ORDER BY enqueuedAtMillis, id")
    abstract suspend fun activeIds(): List<String>
    @Query("SELECT * FROM durable_jobs AS j WHERE j.state IN ('QUEUED', 'RETRYING') AND j.attempts < j.maxAttempts AND j.notBeforeMillis <= :now AND (j.predecessorId IS NULL OR EXISTS (SELECT 1 FROM durable_jobs AS p WHERE p.id = j.predecessorId AND p.state = 'SUCCEEDED')) ORDER BY j.enqueuedAtMillis, j.id")
    abstract suspend fun ready(now: Long): List<DurableJobRow>
    @Query("SELECT * FROM durable_jobs WHERE uniqueName = :name AND state IN ('QUEUED', 'RUNNING', 'RETRYING') ORDER BY enqueuedAtMillis, id")
    abstract suspend fun activeByName(name: String): List<DurableJobRow>
    @Query("UPDATE durable_jobs SET state = 'CANCELLED', runToken = NULL, lastErrorCode = 'REPLACED' WHERE uniqueName = :name AND state IN ('QUEUED', 'RETRYING')")
    abstract suspend fun cancelPendingByName(name: String): Int
    @Query("UPDATE durable_jobs SET state = 'RUNNING', attempts = attempts + 1, runToken = :token WHERE id = :id AND state IN ('QUEUED', 'RETRYING') AND attempts < maxAttempts AND notBeforeMillis <= :now AND (predecessorId IS NULL OR EXISTS (SELECT 1 FROM durable_jobs AS p WHERE p.id = durable_jobs.predecessorId AND p.state = 'SUCCEEDED'))")
    abstract suspend fun claim(id: String, token: String, now: Long): Int
    @Query("UPDATE durable_jobs SET state = 'SUCCEEDED', runToken = NULL, lastErrorCode = NULL WHERE id = :id AND state = 'RUNNING' AND runToken = :token")
    abstract suspend fun succeed(id: String, token: String): Int
    @Query("UPDATE durable_jobs SET state = CASE WHEN attempts >= maxAttempts OR retryStrategy = 'NONE' THEN 'DEAD_LETTER' ELSE 'RETRYING' END, notBeforeMillis = :nextRun, runToken = NULL, lastErrorCode = :error WHERE id = :id AND state = 'RUNNING' AND runToken = :token")
    protected abstract suspend fun updateRetryOrDeadLetter(id: String, token: String, nextRun: Long, error: String): Int
    @Transaction open suspend fun retryOrDeadLetter(id: String, token: String, nextRun: Long, error: String): Int {
        val updated = updateRetryOrDeadLetter(id, token, nextRun, error)
        if (updated == 1 && get(id)?.state == "DEAD_LETTER") cancelSuccessors(id)
        return updated
    }
    @Query("UPDATE durable_jobs SET state = 'DEAD_LETTER', runToken = NULL, lastErrorCode = :error WHERE id = :id AND state = 'RUNNING' AND runToken = :token")
    protected abstract suspend fun updateDeadLetter(id: String, token: String, error: String): Int
    @Query("SELECT id FROM durable_jobs WHERE predecessorId = :id AND state IN ('QUEUED', 'RETRYING')")
    protected abstract suspend fun pendingChildren(id: String): List<String>
    @Query("UPDATE durable_jobs SET state = 'CANCELLED', runToken = NULL, lastErrorCode = 'PREREQUISITE_FAILED' WHERE id = :id AND state IN ('QUEUED', 'RETRYING')")
    protected abstract suspend fun cancelChild(id: String): Int
    private suspend fun cancelSuccessors(id: String) {
        val pending = ArrayDeque<String>()
        val seen = mutableSetOf(id)
        pending.add(id)
        while (pending.isNotEmpty()) {
            for (child in pendingChildren(pending.removeFirst())) {
                if (seen.add(child) && cancelChild(child) == 1) pending.add(child)
            }
        }
    }
    @Transaction open suspend fun deadLetter(id: String, token: String, error: String): Int {
        val updated = updateDeadLetter(id, token, error)
        if (updated == 1) cancelSuccessors(id)
        return updated
    }
}
