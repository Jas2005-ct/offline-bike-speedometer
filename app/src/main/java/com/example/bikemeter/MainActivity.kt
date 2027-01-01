package com.example.bikemeter

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.bikemeter.ui.theme.BikeColors
import com.example.bikemeter.ui.theme.BikeMeterTheme
import com.example.bikemeter.ui.theme.MicroLabelStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        setContent {
            BikeMeterTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = BikeColors.OledBlack
                ) {
                    Screen()
                }
            }
        }
    }
}

private enum class AppTab(val label: String) {
    RIDE("Ride"),
    LOGBOOK("Logbook"),
    GARAGE("Garage")
}

private sealed interface ConfirmAction {
    data class DiscardRecovered(val tripId: Long) : ConfirmAction
    data class DeleteTrip(val tripId: Long) : ConfirmAction
    data class DeleteFill(val fillId: Long) : ConfirmAction
}

private data class UiData(
    val finishedKm: Double = 0.0,
    val activeTrip: Trip? = null,
    val offsetKm: Double = 0.0,
    val mileage: Double? = null,
    val trips: List<Trip> = emptyList(),
    val fills: List<FillEntry> = emptyList()
)

// Hands the CSV to the export callback without capturing stale composition state.
private class ExportHolder { var csv: String = "" }

private fun checkPermissionsAndGps(context: Context): Triple<Boolean, Boolean, Boolean> {
    val hasLocation = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val hasNotifications = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    val gpsEnabled = context.getSystemService(LocationManager::class.java)
        ?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false
    return Triple(hasLocation, hasNotifications, gpsEnabled)
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0) "%d:%02d:%02d".format(hrs, mins, secs)
    else "%02d:%02d".format(mins, secs)
}

@Composable
fun Screen() {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val lifecycleOwner = LocalLifecycleOwner.current
    val db = remember { Db.getInstance(context) }
    val prefs = remember { context.getSharedPreferences("prefs", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val ride by Tracker.ride.collectAsState()

    var currentTab by remember { mutableStateOf(AppTab.RIDE) }
    var refresh by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(UiData()) }
    var confirmAction by remember { mutableStateOf<ConfirmAction?>(null) }
    var keepScreenOn by remember { mutableStateOf(prefs.getBoolean("keep_screen_on", true)) }
    val exporter = remember { ExportHolder() }

    var envState by remember { mutableStateOf(checkPermissionsAndGps(context)) }
    val (hasLocation, hasNotifications, gpsEnabled) = envState

    // Refresh permission and GPS state when returning from Android Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                envState = checkPermissionsAndGps(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // All database work off the UI thread; reload when a ride starts/stops or after edits.
    LaunchedEffect(refresh, ride.running) {
        loaded = withContext(Dispatchers.IO) {
            UiData(
                finishedKm = db.finishedKm(),
                activeTrip = db.activeTrip(),
                offsetKm = db.offsetKm(),
                mileage = db.mileage(),
                trips = db.recentTrips(),
                fills = db.recentFillsWithMileage()
            )
        }
    }

    // Keep screen awake only while tracking, and only if the user left it on.
    DisposableEffect(ride.running, keepScreenOn) {
        if (ride.running && keepScreenOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    fun showNotice(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
        }
    }

    fun serviceIntent(action: String): Intent =
        Intent(context, TrackingService::class.java).setAction(action)

    fun startRide() {
        context.startForegroundService(serviceIntent(TrackingService.ACTION_START))
    }

    fun sendAction(action: String) {
        context.startService(serviceIntent(action))
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(exporter.csv.toByteArray(Charsets.UTF_8))
                }
            }
            showNotice("Export saved")
        }
    }

    val askPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        envState = checkPermissionsAndGps(context)
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) startRide()
        else showNotice("Location permission is required to track a ride")
    }

    fun requestPermissions() {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        askPermissions.launch(list.toTypedArray())
    }

    val liveKm = if (ride.running) ride.km else (loaded.activeTrip?.km ?: 0.0)
    val totalOdo = loaded.offsetKm + loaded.finishedKm + liveKm
    val stoppedOdo = loaded.offsetKm + loaded.finishedKm
    val editingBlocked = ride.running || loaded.activeTrip != null

    Scaffold(
        containerColor = BikeColors.OledBlack,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar(
                containerColor = BikeColors.CardSlate,
                tonalElevation = 0.dp
            ) {
                AppTab.entries.forEach { tab ->
                    val selected = currentTab == tab
                    NavigationBarItem(
                        selected = selected,
                        onClick = { currentTab = tab },
                        icon = {
                            Icon(
                                imageVector = when (tab) {
                                    AppTab.RIDE -> Icons.Default.PlayArrow
                                    AppTab.LOGBOOK -> Icons.AutoMirrored.Filled.List
                                    AppTab.GARAGE -> Icons.Default.Settings
                                },
                                contentDescription = tab.label
                            )
                        },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = BikeColors.OledBlack,
                            selectedTextColor = BikeColors.ElectricCyan,
                            indicatorColor = BikeColors.ElectricCyan,
                            unselectedIconColor = BikeColors.MutedSlate,
                            unselectedTextColor = BikeColors.MutedSlate
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                AppTab.RIDE -> RideCockpitTab(
                    ride = ride,
                    loaded = loaded,
                    totalOdo = totalOdo,
                    hasLocation = hasLocation,
                    hasNotifications = hasNotifications,
                    gpsEnabled = gpsEnabled,
                    onRequestPermissions = ::requestPermissions,
                    onOpenAppSettings = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            )
                        )
                    },
                    onOpenLocationSettings = {
                        context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    },
                    onStart = { if (hasLocation) startRide() else requestPermissions() },
                    onPauseResume = {
                        sendAction(
                            if (ride.paused) TrackingService.ACTION_RESUME
                            else TrackingService.ACTION_PAUSE
                        )
                    },
                    onStop = { sendAction(TrackingService.ACTION_STOP) },
                    onStopShortTap = { showNotice("Hold STOP for 1s to end ride") },
                    onFinishRecovered = { active ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                db.finishTrip(active.id, active.km, active.movingMs, active.topSpeed)
                            }
                            refresh++
                            showNotice("Recovered ride saved")
                        }
                    },
                    onDiscardRecovered = { active ->
                        confirmAction = ConfirmAction.DiscardRecovered(active.id)
                    }
                )

                AppTab.LOGBOOK -> LogbookTab(
                    loaded = loaded,
                    editingBlocked = editingBlocked,
                    stoppedOdo = stoppedOdo,
                    onAddFill = { value ->
                        scope.launch {
                            withContext(Dispatchers.IO) { db.addFill(stoppedOdo, value) }
                            refresh++
                            showNotice("Fill saved")
                        }
                    },
                    onDeleteFill = { id -> confirmAction = ConfirmAction.DeleteFill(id) },
                    onDeleteTrip = { id -> confirmAction = ConfirmAction.DeleteTrip(id) }
                )

                AppTab.GARAGE -> GarageTab(
                    offsetKm = loaded.offsetKm,
                    editingBlocked = editingBlocked,
                    keepScreenOn = keepScreenOn,
                    onSaveOffset = { value ->
                        scope.launch {
                            withContext(Dispatchers.IO) { db.setOffsetKm(value) }
                            refresh++
                            showNotice("Offset saved")
                        }
                    },
                    onToggleKeepScreenOn = { enabled ->
                        keepScreenOn = enabled
                        prefs.edit().putBoolean("keep_screen_on", enabled).apply()
                    },
                    onExportTrips = {
                        scope.launch {
                            exporter.csv = withContext(Dispatchers.IO) { db.exportTripsCsv() }
                            exportLauncher.launch("bikemeter-trips.csv")
                        }
                    },
                    onExportFills = {
                        scope.launch {
                            exporter.csv = withContext(Dispatchers.IO) { db.exportFillsCsv() }
                            exportLauncher.launch("bikemeter-fills.csv")
                        }
                    }
                )
            }
        }
    }

    confirmAction?.let { action ->
        val (title, body, confirmLabel) = when (action) {
            is ConfirmAction.DiscardRecovered -> Triple(
                "Discard unfinished ride?",
                "This removes the recovered trip permanently.",
                "Discard"
            )
            is ConfirmAction.DeleteTrip -> Triple(
                "Delete trip?",
                "This trip will be removed from your odometer and history.",
                "Delete"
            )
            is ConfirmAction.DeleteFill -> Triple(
                "Delete fuel fill?",
                "This fill entry will be removed from your mileage history.",
                "Delete"
            )
        }
        AlertDialog(
            onDismissRequest = { confirmAction = null },
            containerColor = BikeColors.CardSlateElevated,
            title = { Text(title) },
            text = { Text(body, color = BikeColors.MutedSlate) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val pending = action
                        confirmAction = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                when (pending) {
                                    is ConfirmAction.DiscardRecovered -> db.discardTrip(pending.tripId)
                                    is ConfirmAction.DeleteTrip -> db.deleteTrip(pending.tripId)
                                    is ConfirmAction.DeleteFill -> db.deleteFill(pending.fillId)
                                }
                            }
                            refresh++
                        }
                    }
                ) { Text(confirmLabel, color = BikeColors.CrimsonStop) }
            },
            dismissButton = {
                TextButton(onClick = { confirmAction = null }) {
                    Text("Cancel", color = BikeColors.MutedSlate)
                }
            }
        )
    }
}

@Composable
private fun RideCockpitTab(
    ride: Ride,
    loaded: UiData,
    totalOdo: Double,
    hasLocation: Boolean,
    hasNotifications: Boolean,
    gpsEnabled: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onStart: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onStopShortTap: () -> Unit,
    onFinishRecovered: (Trip) -> Unit,
    onDiscardRecovered: (Trip) -> Unit
) {
    val liveKm = if (ride.running) ride.km else (loaded.activeTrip?.km ?: 0.0)
    val liveAvg = if (ride.running) ride.avg else (loaded.activeTrip?.avg ?: 0.0)
    val liveTop = if (ride.running) ride.top else (loaded.activeTrip?.topSpeed ?: 0.0)
    val liveMs = if (ride.running) ride.movingMs else (loaded.activeTrip?.movingMs ?: 0L)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top status + alerts
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusPill(ride = ride)

            if (!hasLocation) {
                AlertBanner(
                    message = "Location permission is needed to track rides.",
                    primaryLabel = "Grant",
                    onPrimary = onRequestPermissions,
                    secondaryLabel = "Settings",
                    onSecondary = onOpenAppSettings
                )
            } else if (!gpsEnabled) {
                AlertBanner(
                    message = "Location is off — GPS cannot work.",
                    primaryLabel = "Turn on GPS",
                    onPrimary = onOpenLocationSettings
                )
            }

            if (ride.running && !hasNotifications) {
                Text(
                    "Notifications are off — use the controls below to pause or stop.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BikeColors.AmberWarn
                )
            }

            loaded.activeTrip?.takeIf { !ride.running }?.let { active ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = BikeColors.CardSlate,
                    border = BorderStroke(1.dp, BikeColors.AmberWarn.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "RECOVERED RIDE · %.2f KM".format(active.km),
                            style = MicroLabelStyle.copy(color = BikeColors.AmberWarn)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onStart,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = BikeColors.ElectricCyan,
                                    contentColor = BikeColors.OledBlack
                                )
                            ) { Text("Resume", fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = { onFinishRecovered(active) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Finish") }
                            OutlinedButton(
                                onClick = { onDiscardRecovered(active) },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = BikeColors.CrimsonStop
                                )
                            ) { Text("Discard") }
                        }
                    }
                }
            }
        }

        // Center Speedometer Gauge
        SpeedometerGauge(speedKmh = ride.speed)

        // Telemetry Grid + Action Dock
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryTile("TRIP", "%.2f km".format(liveKm), Modifier.weight(1f))
                TelemetryTile("MOVING TIME", formatDuration(liveMs), Modifier.weight(1f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryTile("AVERAGE", "%.0f km/h".format(liveAvg), Modifier.weight(1f))
                TelemetryTile("TOP SPEED", "%.0f km/h".format(liveTop), Modifier.weight(1f))
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = BikeColors.CardSlate,
                border = BorderStroke(1.dp, BikeColors.CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("TOTAL ODOMETER", style = MicroLabelStyle)
                    Text(
                        "%.1f km".format(totalOdo),
                        style = TextStyle(
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                            color = BikeColors.TextPrimary
                        )
                    )
                }
            }

            if (!ride.running) {
                Button(
                    modifier = Modifier.fillMaxWidth().height(68.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BikeColors.ElectricCyan,
                        contentColor = BikeColors.OledBlack
                    ),
                    onClick = onStart
                ) {
                    Text("START RIDE", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        modifier = Modifier.weight(1f).height(68.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (ride.paused) BikeColors.EmeraldOk else BikeColors.CardSlateElevated,
                            contentColor = if (ride.paused) BikeColors.OledBlack else BikeColors.TextPrimary
                        ),
                        border = if (ride.paused) null else BorderStroke(1.dp, BikeColors.CardBorder),
                        onClick = onPauseResume
                    ) {
                        Text(
                            if (ride.paused) "RESUME" else "PAUSE",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    HoldToStopButton(
                        modifier = Modifier.weight(1f).height(68.dp),
                        onConfirmStop = onStop,
                        onShortTap = onStopShortTap
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(ride: Ride) {
    val (dotColor, label) = when {
        !ride.running -> BikeColors.MutedSlate to "READY"
        ride.paused -> BikeColors.AmberWarn to "PAUSED"
        !ride.gpsOk -> BikeColors.AmberWarn to "WAITING FOR GPS…"
        else -> {
            val acc = ride.accuracyMeters?.let { " · ±${it.roundToInt()} m" } ?: ""
            BikeColors.EmeraldOk to "GPS LOCKED$acc"
        }
    }
    Surface(
        shape = CircleShape,
        color = BikeColors.CardSlate,
        border = BorderStroke(1.dp, BikeColors.CardBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(label, style = MicroLabelStyle.copy(color = BikeColors.TextPrimary))
        }
    }
}

@Composable
private fun AlertBanner(
    message: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = BikeColors.CrimsonStop.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, BikeColors.CrimsonStop.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = BikeColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (secondaryLabel != null && onSecondary != null) {
                TextButton(onClick = onSecondary) { Text(secondaryLabel) }
            }
            Button(
                onClick = onPrimary,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) { Text(primaryLabel) }
        }
    }
}

@Composable
private fun SpeedometerGauge(speedKmh: Double) {
    val maxGaugeKmh = 120f
    val targetFraction = (speedKmh.toFloat() / maxGaugeKmh).coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = tween(durationMillis = 250),
        label = "speedGauge"
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(230.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 14.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            val topLeft = Offset(inset, inset)
            val startAngle = 145f
            val sweepAngle = 250f

            drawArc(
                color = BikeColors.CardSlateElevated,
                startAngle = startAngle,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
            if (animatedFraction > 0.005f) {
                drawArc(
                    color = BikeColors.ElectricCyan,
                    startAngle = startAngle,
                    sweepAngle = sweepAngle * animatedFraction,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "%.0f".format(speedKmh),
                style = TextStyle(
                    fontSize = 88.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFeatureSettings = "tnum",
                    color = BikeColors.TextPrimary
                )
            )
            Text("KM/H", style = MicroLabelStyle.copy(fontSize = 13.sp))
        }
    }
}

@Composable
private fun TelemetryTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = BikeColors.CardSlate,
        border = BorderStroke(1.dp, BikeColors.CardBorder),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(label, style = MicroLabelStyle)
            Text(
                value,
                style = TextStyle(
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                    color = BikeColors.TextPrimary
                )
            )
        }
    }
}

@Composable
private fun HoldToStopButton(
    modifier: Modifier = Modifier,
    onConfirmStop: () -> Unit,
    onShortTap: () -> Unit
) {
    var pressing by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(pressing) {
        if (!pressing) {
            progress = 0f
            return@LaunchedEffect
        }
        val totalMs = 900L
        val stepMs = 16L
        var elapsed = 0L
        while (pressing && elapsed < totalMs) {
            delay(stepMs)
            elapsed += stepMs
            progress = (elapsed.toFloat() / totalMs).coerceIn(0f, 1f)
        }
        if (pressing && elapsed >= totalMs) {
            pressing = false
            progress = 0f
            onConfirmStop()
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(BikeColors.CrimsonStop.copy(alpha = 0.16f))
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        pressing = true
                        val released = tryAwaitRelease()
                        if (released && pressing) {
                            pressing = false
                            onShortTap()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (progress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progress)
                    .align(Alignment.CenterStart)
                    .background(BikeColors.CrimsonStop.copy(alpha = 0.55f))
            )
        }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Transparent,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, BikeColors.CrimsonStop.copy(alpha = 0.65f))
        ) {}
        Text(
            text = if (pressing) "HOLD…" else "HOLD TO STOP",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = BikeColors.CrimsonStop
        )
    }
}

@Composable
private fun LogbookTab(
    loaded: UiData,
    editingBlocked: Boolean,
    stoppedOdo: Double,
    onAddFill: (Double) -> Unit,
    onDeleteFill: (Long) -> Unit,
    onDeleteTrip: (Long) -> Unit
) {
    var litres by remember { mutableStateOf("") }
    var fillError by remember { mutableStateOf<String?>(null) }
    val dateFmt = remember { SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Mileage Hero Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = BikeColors.CardSlate,
            border = BorderStroke(1.dp, BikeColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("LATEST FUEL MILEAGE", style = MicroLabelStyle)
                Text(
                    loaded.mileage?.let { "%.1f km/l".format(it) } ?: "Needs 2 full tanks",
                    style = TextStyle(
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = if (loaded.mileage != null) BikeColors.ElectricCyan else BikeColors.MutedSlate
                    )
                )
            }
        }

        // Add Fill Card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = BikeColors.CardSlate,
            border = BorderStroke(1.dp, BikeColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("LOG FULL-TANK FILL", style = MicroLabelStyle)
                if (editingBlocked) {
                    Text(
                        "Stop the active ride before saving a fill.",
                        style = MaterialTheme.typography.bodySmall,
                        color = BikeColors.AmberWarn
                    )
                }
                OutlinedTextField(
                    value = litres,
                    onValueChange = { litres = it; fillError = null },
                    label = { Text("Litres filled") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    isError = fillError != null,
                    supportingText = { fillError?.let { Text(it) } },
                    enabled = !editingBlocked,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    enabled = !editingBlocked,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val value = litres.toDoubleOrNull()
                        if (value == null || value <= 0) {
                            fillError = "Enter litres greater than 0"
                        } else if (stoppedOdo <= 0) {
                            fillError = "Odometer is 0 — record a ride or set the offset in Garage first"
                        } else {
                            onAddFill(value)
                            litres = ""
                        }
                    }
                ) { Text("Save fill", fontWeight = FontWeight.Bold) }
            }
        }

        // Recent Fills
        Text("RECENT FILLS", style = MicroLabelStyle)
        if (loaded.fills.isEmpty()) {
            Text("No fuel fills logged yet", style = MaterialTheme.typography.bodySmall, color = BikeColors.MutedSlate)
        }
        loaded.fills.forEach { entry ->
            val fill = entry.fill
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = BikeColors.CardSlate,
                border = BorderStroke(1.dp, BikeColors.CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "%.2f L  @  %.1f km".format(fill.litres, fill.odoKm),
                            fontWeight = FontWeight.SemiBold,
                            color = BikeColors.TextPrimary
                        )
                        val sub = buildString {
                            append(dateFmt.format(fill.createdAt))
                            entry.kmPerLitre?.let { append("  ·  %.1f km/l".format(it)) }
                        }
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = BikeColors.MutedSlate)
                    }
                    IconButton(onClick = { onDeleteFill(fill.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete fill", tint = BikeColors.MutedSlate)
                    }
                }
            }
        }

        // Recent Trips
        Text("RECENT TRIPS", style = MicroLabelStyle)
        if (loaded.trips.isEmpty()) {
            Text("No finished trips yet", style = MaterialTheme.typography.bodySmall, color = BikeColors.MutedSlate)
        }
        loaded.trips.forEach { trip ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = BikeColors.CardSlate,
                border = BorderStroke(1.dp, BikeColors.CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "%.2f km  ·  %s".format(trip.km, formatDuration(trip.movingMs)),
                            fontWeight = FontWeight.SemiBold,
                            color = BikeColors.TextPrimary
                        )
                        Text(
                            "%s  ·  Avg %.0f  ·  Top %.0f km/h".format(
                                dateFmt.format(trip.startedAt), trip.avg, trip.topSpeed
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = BikeColors.MutedSlate
                        )
                    }
                    IconButton(onClick = { onDeleteTrip(trip.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete trip", tint = BikeColors.MutedSlate)
                    }
                }
            }
        }
    }
}

@Composable
private fun GarageTab(
    offsetKm: Double,
    editingBlocked: Boolean,
    keepScreenOn: Boolean,
    onSaveOffset: (Double) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onExportTrips: () -> Unit,
    onExportFills: () -> Unit
) {
    var offsetText by remember { mutableStateOf("") }
    var offsetError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = BikeColors.CardSlate,
            border = BorderStroke(1.dp, BikeColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("ODOMETER OFFSET", style = MicroLabelStyle)
                Text(
                    "Current: %.1f km".format(offsetKm),
                    style = TextStyle(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = BikeColors.TextPrimary
                    )
                )
                Text(
                    "Set this if your bike's real odometer differs. Total = offset + recorded trips. " +
                        "Set it once before your first fill — changing it between fills shifts the next mileage interval.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BikeColors.MutedSlate
                )
                OutlinedTextField(
                    value = offsetText,
                    onValueChange = { offsetText = it; offsetError = null },
                    label = { Text("New offset in km") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    isError = offsetError != null,
                    supportingText = { offsetError?.let { Text(it) } },
                    enabled = !editingBlocked,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    enabled = !editingBlocked,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val value = offsetText.toDoubleOrNull()
                        if (value == null || value < 0) {
                            offsetError = "Enter a number ≥ 0"
                        } else {
                            onSaveOffset(value)
                            offsetText = ""
                        }
                    }
                ) { Text("Save offset", fontWeight = FontWeight.Bold) }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = BikeColors.CardSlate,
            border = BorderStroke(1.dp, BikeColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Keep screen on", fontWeight = FontWeight.SemiBold, color = BikeColors.TextPrimary)
                    Text(
                        "Prevent display sleep while tracking a ride",
                        style = MaterialTheme.typography.bodySmall,
                        color = BikeColors.MutedSlate
                    )
                }
                Switch(checked = keepScreenOn, onCheckedChange = onToggleKeepScreenOn)
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = BikeColors.CardSlate,
            border = BorderStroke(1.dp, BikeColors.CardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("BACKUP & EXPORT", style = MicroLabelStyle)
                Text(
                    "Export CSV backups before uninstalling or clearing app data — uninstalling deletes the local database.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BikeColors.MutedSlate
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(onClick = onExportTrips, modifier = Modifier.weight(1f)) {
                        Text("Trips CSV")
                    }
                    OutlinedButton(onClick = onExportFills, modifier = Modifier.weight(1f)) {
                        Text("Fills CSV")
                    }
                }
            }
        }
    }
}
