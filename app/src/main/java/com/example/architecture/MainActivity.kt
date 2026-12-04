package com.example.architecture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.architecture.domain.AppTheme
import com.example.architecture.domain.SampleSource
import com.example.architecture.session.SessionRuntime
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import com.example.architecture.settings.SettingsScreen
import com.example.architecture.security.ScreenPrivacy
import com.example.architecture.tracking.TrackingScreen
import com.example.architecture.tracking.TrackingViewModel
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

private const val TRACKING = "tracking"
private const val SETTINGS = "settings"
private const val DIAGNOSTICS = "diagnostics"
private const val CAPTURE = "capture"
private const val START = "start"

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var sessionCleanupController: SessionCleanupController
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ScreenPrivacy.apply(this)
        setContent {
            val themes: ThemeViewModel = hiltViewModel()
            val theme by themes.theme.collectAsStateWithLifecycle()
            val cleanupStatus by sessionCleanupController.status.collectAsStateWithLifecycle()
            val sessionAvailable by SessionRuntime.gate.isOpen.collectAsStateWithLifecycle()
            val nav = rememberNavController()
            val entry by nav.currentBackStackEntryAsState()
            val route = entry?.destination?.route ?: TRACKING
            com.example.architecture.uikit.AppTheme(theme == AppTheme.DARK, theme == AppTheme.HIGH_CONTRAST) {
                Scaffold(bottomBar = {
                    NavigationBar {
                        NavigationBarItem(selected = route == TRACKING, onClick = { nav.navigate(TRACKING) { popUpTo(TRACKING) { saveState = true }; launchSingleTop = true; restoreState = true } }, icon = { Text("●") }, label = { Text("Locations") })
                        NavigationBarItem(selected = route == SETTINGS, onClick = { nav.navigate(SETTINGS) { popUpTo(TRACKING) { saveState = true }; launchSingleTop = true; restoreState = true } }, icon = { Text("◐") }, label = { Text("Settings") })
                    }
                }) { padding ->
                    NavHost(navController = nav, startDestination = TRACKING, modifier = Modifier.padding(padding)) {
                        composable(TRACKING) {
                            val model: TrackingViewModel = hiltViewModel()
                            val state by model.state.collectAsStateWithLifecycle()
                            var pendingAction by rememberSaveable { mutableStateOf(CAPTURE) }
                            // Do not restore an in-flight permission request after process recreation.
                            var pendingGeneration by remember { mutableStateOf<Long?>(null) }
                            var showRationale by rememberSaveable { mutableStateOf(false) }
                            var showDenied by rememberSaveable { mutableStateOf(false) }
                            var showNotificationRationale by rememberSaveable { mutableStateOf(false) }
                            suspend fun capture() {
                                val source = CancellationTokenSource()
                                val location = try {
                                    withTimeoutOrNull(15_000) {
                                        suspendCancellableCoroutine<android.location.Location?> { continuation ->
                                            continuation.invokeOnCancellation { source.cancel() }
                                            try {
                                                LocationServices.getFusedLocationProviderClient(this@MainActivity)
                                                    .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, source.token)
                                                    .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
                                                    .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
                                            } catch (_: SecurityException) { if (continuation.isActive) continuation.resume(null) }
                                        }
                                    }
                                } catch (_: SecurityException) { null }
                                if (location == null) model.showMessage("Location unavailable. Check device location settings and try again.")
                                else model.recordNow(location.latitude, location.longitude)
                            }
                            fun runForPendingSession(action: suspend () -> Unit) {
                                val generation = pendingGeneration ?: return
                                lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    if (SessionRuntime.gate.withPermitForGeneration(generation, action) is AppResult.Failure) {
                                        pendingGeneration = null
                                        model.showMessage("The session changed. Please try again.")
                                    }
                                }
                            }
                            val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                                if (!granted) model.showMessage("Notifications are off. You can stop tracking in this app or the system task manager.")
                                runForPendingSession { try { model.startTracking() } finally { pendingGeneration = null } }
                            }
                            fun startWithNotification() {
                                if (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) { model.startTracking(); pendingGeneration = null }
                                else if (ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)) showNotificationRationale = true
                                else notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            fun executeAction() { runForPendingSession { if (pendingAction == START) startWithNotification() else try { capture() } finally { pendingGeneration = null } } }
                            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
                                if (grants.values.any { it }) executeAction() else {
                                    pendingGeneration = null
                                    model.showMessage("Location permission was not granted.")
                                    if (!ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) && !ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION)) showDenied = true
                                }
                            }
                            fun requestLocation(action: String) {
                                if (pendingGeneration != null) return
                                lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    val generation = SessionRuntime.gate.openGeneration() ?: return@launch
                                    pendingGeneration = generation
                                    pendingAction = action
                                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) executeAction()
                                    else if (ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) || ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION)) showRationale = true
                                    else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                                }
                            }
                            fun addTestSample() {
                                lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    val generation = SessionRuntime.gate.openGeneration() ?: return@launch
                                    SessionRuntime.gate.withPermitForGeneration(generation) { model.recordNow(51.5074, -0.1278, SampleSource.DEMO) }
                                }
                            }
                            TrackingScreen(state, onCapture = { requestLocation(CAPTURE) }, onStartTracking = { requestLocation(START) }, onStopTracking = model::stopTracking, onModeSelected = model::selectMode, onTestSample = if (BuildConfig.DEBUG) (::addTestSample) else null)
                            if (showRationale) AlertDialog(onDismissRequest = { showRationale = false; pendingGeneration = null }, title = { Text("Location access") }, text = { Text("Allow location access to save your position. Approximate location is sufficient.") }, confirmButton = { TextButton(onClick = { showRationale = false; permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }) { Text("Continue") } }, dismissButton = { TextButton(onClick = { showRationale = false; pendingGeneration = null }) { Text("Cancel") } })
                            if (showDenied) AlertDialog(onDismissRequest = { showDenied = false }, title = { Text("Location access is off") }, text = { Text("You can enable location access in app settings when you want to use location features.") }, confirmButton = { TextButton(onClick = { showDenied = false; startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }) { Text("Open settings") } }, dismissButton = { TextButton(onClick = { showDenied = false }) { Text("Not now") } })
                            if (showNotificationRationale) AlertDialog(onDismissRequest = { showNotificationRationale = false; pendingGeneration = null }, title = { Text("Tracking notification") }, text = { Text("Allow notifications to see and stop tracking from the notification drawer.") }, confirmButton = { TextButton(onClick = { showNotificationRationale = false; if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Continue") } }, dismissButton = { TextButton(onClick = { showNotificationRationale = false; model.showMessage("Notifications are off. You can stop tracking in this app or the system task manager."); runForPendingSession { try { model.startTracking() } finally { pendingGeneration = null } } }) { Text("Not now") } })
                        }
                        composable(SETTINGS) { SettingsScreen(theme, themes::select, cleanupStatus, sessionAvailable, sessionCleanupController::clear, sessionCleanupController::retryRecovery, if (BuildConfig.DEBUG) ({ nav.navigate(DIAGNOSTICS) }) else null) }
                        if (BuildConfig.DEBUG) composable(DIAGNOSTICS) { DebugToolsRoute(theme, themes::select) { nav.popBackStack() } }
                    }
                }
            }
        }
    }
}
