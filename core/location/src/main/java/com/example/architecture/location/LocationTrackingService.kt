package com.example.architecture.location

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import com.google.android.gms.location.*
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first

@AndroidEntryPoint
class LocationTrackingService : Service() {
    @Inject lateinit var tracker: AndroidLocationTracker
    @Inject lateinit var repository: LocationRepository
    @Inject lateinit var config: OperationalConfigPort
    @Inject lateinit var session: SessionAvailability
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fixes = Channel<Location>(64)
    private val client by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var previous: LocationSample? = null
    private var consumer: Job? = null
    private var failed = false
    private var destroyed = false
    private var stopping = false
    private var requestGeneration = 0
    private var currentMode: TrackingMode? = null
    private var trackingGeneration = 0L
    private var sessionWasAvailable = false
    private var waitingForSession: Job? = null
    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (!session.available.value || trackingGeneration != tracker.currentGeneration()) return
            for (fix in result.locations) if (fixes.trySend(fix).isFailure && !destroyed && !stopping) { fail(TrackingFailure.STORAGE); break }
        }
    }
    private val deviceState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val mode = currentMode ?: return
            if (stopping || failed || destroyed || !session.available.value) return
            try {
                if (!hasLocationPermission()) fail(TrackingFailure.PERMISSION)
                else if (!locationEnabled()) fail(TrackingFailure.LOCATION_DISABLED)
                else requestUpdates(mode)
            } catch (_: RuntimeException) { fail(TrackingFailure.PROVIDER) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        tracker.serviceCreated()
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply { addAction(LocationManager.MODE_CHANGED_ACTION) }
        ContextCompat.registerReceiver(this, deviceState, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch(Dispatchers.Main) {
            config.flags.collect { flags ->
                if (!flags.trackingEnabled && currentMode != null && !stopping) stopTracking()
            }
        }
        scope.launch(Dispatchers.Main) {
            session.available.collect { available ->
                val previouslyAvailable = sessionWasAvailable
                sessionWasAvailable = available
                if (previouslyAvailable && !available && currentMode != null && !stopping) stopTracking(discardPending = true)
            }
        }
        consumer = scope.launch {
            try {
                previous = repository.observeSamples().first().firstOrNull { it.source == SampleSource.TRACKING }
                for (fix in fixes) {
                    val sample = try { LocationSample(fix.latitude, fix.longitude, fix.time, SampleSource.TRACKING) } catch (_: IllegalArgumentException) { continue }
                    if (!LocationSampleFilter.accepts(previous, sample, if (fix.hasAccuracy()) fix.accuracy else null)) continue
                    when (repository.record(sample)) {
                        is AppResult.Success -> previous = sample
                        is AppResult.Failure -> withContext(Dispatchers.Main) { fail(TrackingFailure.STORAGE) }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { withContext(Dispatchers.Main) { fail(TrackingFailure.STORAGE) } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences(AndroidLocationTracker.PREFERENCES, MODE_PRIVATE)
        if (intent?.action == AndroidLocationTracker.ACTION_STOP) {
            stopTracking()
            return START_NOT_STICKY
        }
        // Every foreground start must be promoted, including a stale request that will
        // immediately be rejected. Otherwise Android can terminate the process.
        try {
            ServiceCompat.startForeground(this, 101, notification(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            tracker.serviceForeground()
        } catch (_: SecurityException) {
            fail(TrackingFailure.PERMISSION); return START_NOT_STICKY
        } catch (_: RuntimeException) {
            fail(TrackingFailure.START_FAILED); return START_NOT_STICKY
        }
        if (stopping) return START_NOT_STICKY
        val generation = prefs.getLong(AndroidLocationTracker.GENERATION, 0L)
        if (intent?.action == AndroidLocationTracker.ACTION_START &&
            intent.getLongExtra(AndroidLocationTracker.EXTRA_GENERATION, Long.MIN_VALUE) != generation) {
            if (currentMode == null) stopSelfResult(startId)
            return if (currentMode == null) START_NOT_STICKY else START_STICKY
        }
        trackingGeneration = generation
        val name = intent?.getStringExtra(AndroidLocationTracker.EXTRA_MODE) ?: prefs.getString(AndroidLocationTracker.EXTRA_MODE, null)
        val mode = TrackingMode.entries.firstOrNull { it.name == name }
        if (mode == null || (intent == null && !prefs.getBoolean(AndroidLocationTracker.ACTIVE, false))) {
            stopSelf(); return START_NOT_STICKY
        }
        try {
            if (!config.flags.value.trackingEnabled) { fail(TrackingFailure.DISABLED_BY_CONFIG); return START_NOT_STICKY }
            if (!hasLocationPermission()) { fail(TrackingFailure.PERMISSION); return START_NOT_STICKY }
            if (!locationEnabled()) { fail(TrackingFailure.LOCATION_DISABLED); return START_NOT_STICKY }
            currentMode = mode
            waitingForSession?.cancel()
            if (session.available.value) {
                sessionWasAvailable = true
                requestUpdates(mode)
            } else {
                tracker.update(TrackingStatus.Starting(mode))
                waitingForSession = scope.launch(Dispatchers.Main) {
                    val ready = withTimeoutOrNull(10_000) { session.available.first { it } } != null
                    if (!ready && !stopping && !destroyed) fail(TrackingFailure.SESSION_UNAVAILABLE)
                    else if (ready && !stopping && !destroyed && currentMode == mode) {
                        sessionWasAvailable = true
                        requestUpdates(mode)
                    }
                }
            }
            return START_STICKY
        } catch (_: SecurityException) {
            fail(TrackingFailure.PERMISSION)
        } catch (_: RuntimeException) {
            fail(TrackingFailure.START_FAILED)
        }
        return START_NOT_STICKY
    }

    private fun requestUpdates(mode: TrackingMode) {
        if (!session.available.value || trackingGeneration != tracker.currentGeneration()) { stopTracking(discardPending = true); return }
        val saver = (getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        val priority = when {
            mode == TrackingMode.PASSIVE -> Priority.PRIORITY_PASSIVE
            mode == TrackingMode.HIGH_ACCURACY && !saver -> Priority.PRIORITY_HIGH_ACCURACY
            else -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
        }
        val interval = if (priority == Priority.PRIORITY_HIGH_ACCURACY) 10_000L else 60_000L
        val request = LocationRequest.Builder(priority, interval).setMinUpdateIntervalMillis(interval).build()
        val generation = ++requestGeneration
        tracker.update(TrackingStatus.Starting(mode))
        val removalTask = try { client.removeLocationUpdates(callback) }
        catch (_: SecurityException) { fail(TrackingFailure.PERMISSION); return }
        catch (_: RuntimeException) { fail(TrackingFailure.PROVIDER); return }
        removalTask.addOnCompleteListener { removal ->
            if (generation != requestGeneration || destroyed || stopping || failed) return@addOnCompleteListener
            if (!session.available.value || trackingGeneration != tracker.currentGeneration()) { stopTracking(discardPending = true); return@addOnCompleteListener }
            if (!removal.isSuccessful) { fail(TrackingFailure.PROVIDER); return@addOnCompleteListener }
            try {
                client.requestLocationUpdates(request, callback, Looper.getMainLooper())
                    .addOnSuccessListener {
                        if (generation == requestGeneration && !destroyed && !stopping && !failed && !session.available.value) {
                            stopTracking(discardPending = true)
                        } else if (generation == requestGeneration && !destroyed && !stopping && !failed) {
                            if (tracker.persistActiveIfAllowed(mode, trackingGeneration)) tracker.update(TrackingStatus.Active(mode, saver))
                            else stopTracking(discardPending = true)
                        }
                    }.addOnFailureListener { if (generation == requestGeneration && !destroyed && !stopping) fail(TrackingFailure.PROVIDER) }
            } catch (_: SecurityException) { fail(TrackingFailure.PERMISSION) }
            catch (_: RuntimeException) { fail(TrackingFailure.PROVIDER) }
        }
    }

    private fun stopTracking(discardPending: Boolean = false) {
        if (stopping) return
        stopping = true
        waitingForSession?.cancel()
        requestGeneration++
        currentMode = null
        getSharedPreferences(AndroidLocationTracker.PREFERENCES, MODE_PRIVATE).edit().putBoolean(AndroidLocationTracker.ACTIVE, false).apply()
        tracker.update(TrackingStatus.Stopping)
        try { client.removeLocationUpdates(callback) } catch (_: RuntimeException) { }
        if (discardPending) { fixes.cancel(); consumer?.cancel() } else fixes.close()
        scope.launch {
            consumer?.join()
            withContext(Dispatchers.Main) { stopSelf() }
        }
    }

    private fun hasLocationPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun locationEnabled(): Boolean {
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    private fun notification(): android.app.Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("location_tracking", "Location tracking", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = Intent(this, LocationTrackingService::class.java).setAction(AndroidLocationTracker.ACTION_STOP)
        val stop = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "location_tracking")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Location tracking is active")
            .setContentText("Waiting for or saving location updates on this device.")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun fail(reason: TrackingFailure) {
        if (failed || destroyed) return
        failed = true
        getSharedPreferences(AndroidLocationTracker.PREFERENCES, MODE_PRIVATE).edit().putBoolean(AndroidLocationTracker.ACTIVE, false).apply()
        tracker.update(TrackingStatus.Failed(reason))
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        requestGeneration++
        unregisterReceiver(deviceState)
        try { client.removeLocationUpdates(callback) } catch (_: RuntimeException) { }
        fixes.close()
        scope.cancel()
        if (!failed) tracker.update(TrackingStatus.Stopped)
        tracker.serviceDestroyed()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
