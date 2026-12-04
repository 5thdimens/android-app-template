package com.example.architecture.data

import android.content.Context
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Clears Room-declared tables only. Invoke after producers stop and admitted work drains. */
class SessionRecordWiper(private val context: Context) {
    suspend fun clear(): AppResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val database = LocationDatabase.get(context.applicationContext)
            val helper = database.openHelper.writableDatabase
            helper.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (name !in KNOWN_TABLES && !name.startsWith("sqlite_")) {
                        error("Unmanaged table prevents complete session cleanup")
                    }
                }
            }
            database.clearAllTables()
            database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                if (!cursor.moveToFirst() || cursor.getInt(0) != 0) error("Could not checkpoint cleared database")
            }
            AppResult.Success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppResult.Failure(AppError.System("SESSION_RECORD_CLEAR_FAILED")) }
    }
    private companion object {
        val KNOWN_TABLES = setOf("locations", "outbox", "durable_jobs", "room_master_table", "android_metadata")
    }
}
