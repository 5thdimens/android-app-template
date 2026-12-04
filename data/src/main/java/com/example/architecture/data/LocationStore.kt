package com.example.architecture.data

import android.content.Context
import androidx.work.*
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll

class LocationStore(context: Context) : LocationRepository, JobScheduler, JobMonitor {
    private val appContext = context.applicationContext
    private suspend fun dao() = LocationDatabase.get(appContext).locations()
    override fun observeSamples() = flow { emitAll(dao().observeLocations().map { rows -> rows.map { LocationSample(it.latitude, it.longitude, it.recordedAtMillis, SampleSource.valueOf(it.source)) } }) }
    override fun observeJobs() = flow { emitAll(dao().observeOutbox().map { rows -> rows.map { JobSnapshot(it.locationId, JobState.valueOf(it.state), it.attempts) } }) }
    override suspend fun record(sample: LocationSample): AppResult<Unit> = try {
        dao().insertWithOutbox(LocationRow(UUID.randomUUID().toString(), sample.latitude, sample.longitude, sample.recordedAtMillis, sample.source.name))
        scheduleSync()
    } catch (e: CancellationException) { throw e } catch (e: Exception) { AppResult.Failure(AppError.System("LOCATION_SAVE_FAILED", e)) }
    override suspend fun scheduleSync(): AppResult<Unit> = try {
        val work = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(JOB_TYPE_KEY to SYNC_LOCATIONS))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        withContext(Dispatchers.IO) { WorkManager.getInstance(appContext).enqueueUniqueWork("sync-locations", ExistingWorkPolicy.APPEND_OR_REPLACE, work).result.get() }
        AppResult.Success(Unit)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { AppResult.Failure(AppError.System("SYNC_SCHEDULE_FAILED", e)) }
}
