package com.example.bikemeter

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }
}

private data class UiData(
    val finishedKm: Double = 0.0,
    val activeTrip: Trip? = null,
    val offsetKm: Double = 0.0,
    val mileage: Double? = null,
    val trips: List<Trip> = emptyList(),
    val fills: List<Fill> = emptyList()
)

// Hands the CSV to the export callback without capturing stale composition state.
private class ExportHolder { var csv: String = "" }

@Composable
fun Screen() {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val db = remember { Db.getInstance(context) }
    val prefs = remember { context.getSharedPreferences("prefs", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val ride by Tracker.ride.collectAsState()

    var refresh by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(UiData()) }
    var litres by remember { mutableStateOf("") }
    var fillError by remember { mutableStateOf<String?>(null) }
    var offsetText by remember { mutableStateOf("") }
    var offsetError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var keepScreenOn by remember { mutableStateOf(prefs.getBoolean("keep_screen_on", true)) }
    val exporter = remember { ExportHolder() }

    val hasLocation = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val hasNotifications = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    val gpsEnabled = context.getSystemService(LocationManager::class.java)
        ?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false

    // All database work off the UI thread; reload when a ride starts/stops or
    // after any edit (fill, delete, offset, recovery action).
    LaunchedEffect(refresh, ride.running) {
        loaded = withContext(Dispatchers.IO) {
            UiData(
                finishedKm = db.finishedKm(),
                activeTrip = db.activeTrip(),
                offsetKm = db.offsetKm(),
                mileage = db.mileage(),
                trips = db.recentTrips(),
                fills = db.recentFills()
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

    fun serviceIntent(action: String): Intent =
        Intent(context, TrackingService::class.java).setAction(action)

    fun startRide() {
        context.startForegroundService(serviceIntent(TrackingService.ACTION_START))
    }

    fun sendAction(action: String) {
        // Pause/Resume/Stop go to the already-running foreground service.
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
            notice = "Export saved"
        }
    }

    val ask = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) startRide()
        else notice = "Location permission is required to track a ride"
    }

    fun requestPermissions() {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        ask.launch(list.toTypedArray())
    }

    val liveKm = if (ride.running) ride.km else (loaded.activeTrip?.km ?: 0.0)
    val total = loaded.offsetKm + loaded.finishedKm + liveKm
    val stoppedOdo = loaded.offsetKm + loaded.finishedKm
    val editingBlocked = ride.running || loaded.activeTrip != null
    val dateFmt = remember { SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()) }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("%.0f".format(ride.speed), fontSize = 130.sp)
        Text("km/h")
        Text(
            when {
                !ride.running -> "Ready"
                ride.paused -> "Paused"
                !ride.gpsOk -> "Waiting for GPS…"
                else -> "Tracking"
            },
            style = MaterialTheme.typography.titleMedium
        )

        if (!hasLocation) {
            Text("Location permission is needed to track rides.", color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { requestPermissions() }) { Text("Grant permission") }
                OutlinedButton(onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        )
                    )
                }) { Text("Open settings") }
            }
        } else if (!gpsEnabled) {
            Text("Location is off — GPS cannot work.", color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }) { Text("Turn on location") }
        }
        if (ride.running && !hasNotifications) {
            Text(
                "Notifications are off, so notification Pause/Stop controls are hidden. " +
                    "Use the buttons below, or enable notifications in system settings.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { notice = null }) { Text("Dismiss") }
        }

        Text("Trip: %.2f km".format(if (ride.running) ride.km else liveKm), fontSize = 28.sp)
        Text(
            "Average: %.0f km/h   Top: %.0f km/h".format(
                if (ride.running) ride.avg else loaded.activeTrip?.avg ?: 0.0,
                if (ride.running) ride.top else loaded.activeTrip?.topSpeed ?: 0.0
            ), fontSize = 20.sp
        )
        Text("Total: %.1f km".format(total), fontSize = 20.sp)

        if (!ride.running) {
            Button(
                modifier = Modifier.fillMaxWidth().height(72.dp),
                onClick = { if (hasLocation) startRide() else requestPermissions() }
            ) { Text("START", fontSize = 24.sp) }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    modifier = Modifier.weight(1f).height(72.dp),
                    onClick = {
                        sendAction(
                            if (ride.paused) TrackingService.ACTION_RESUME
                            else TrackingService.ACTION_PAUSE
                        )
                    }
                ) { Text(if (ride.paused) "RESUME" else "PAUSE", fontSize = 22.sp) }
                Button(
                    modifier = Modifier.weight(1f).height(72.dp),
                    onClick = { sendAction(TrackingService.ACTION_STOP) }
                ) { Text("STOP", fontSize = 22.sp) }
            }
        }

        // A checkpointed ride from a kill/crash: resume it, finish it, or drop it.
        loaded.activeTrip?.takeIf { !ride.running }?.let { active ->
            HorizontalDivider()
            Text("Recovered unfinished ride: %.2f km".format(active.km),
                style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (hasLocation) startRide() else requestPermissions()
                }) { Text("Resume") }
                OutlinedButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            db.finishTrip(active.id, active.km, active.movingMs, active.topSpeed)
                        }
                        refresh++
                    }
                }) { Text("Finish") }
                OutlinedButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { db.discardTrip(active.id) }
                        refresh++
                    }
                }) { Text("Discard") }
            }
        }

        HorizontalDivider()
        Text("Mileage: " + (loaded.mileage?.let { "%.1f km/l".format(it) } ?: "needs 2 full tanks"))
        if (editingBlocked) {
            Text("Stop the ride before saving a fill.", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(
            value = litres,
            onValueChange = { litres = it; fillError = null },
            label = { Text("Litres filled (full tank)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            isError = fillError != null,
            supportingText = { fillError?.let { Text(it) } },
            enabled = !editingBlocked
        )
        Button(
            enabled = !editingBlocked,
            onClick = {
                val value = litres.toDoubleOrNull()
                if (value == null || value <= 0) {
                    fillError = "Enter litres greater than 0"
                } else if (stoppedOdo <= 0) {
                    fillError = "Odometer is 0 — record a ride or set the offset below first"
                } else {
                    scope.launch {
                        withContext(Dispatchers.IO) { db.addFill(stoppedOdo, value) }
                        litres = ""
                        refresh++
                        notice = "Fill saved"
                    }
                }
            }
        ) { Text("Save fill") }

        loaded.fills.forEach { fill ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "%s  %.3f L @ %.1f km".format(
                        dateFmt.format(fill.createdAt), fill.litres, fill.odoKm
                    ), modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { db.deleteFill(fill.id) }
                        refresh++
                    }
                }) { Text("Delete") }
            }
        }

        HorizontalDivider()
        Text("Odometer offset: %.1f km".format(loaded.offsetKm),
            style = MaterialTheme.typography.titleMedium)
        Text(
            "Set this if your real odometer differs (e.g. you started using the app " +
                "mid-bike-life, or a trip was lost). Total = offset + recorded trips. " +
                "Set it once, before your first fill — changing it between fills shifts " +
                "the next mileage interval.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = offsetText,
            onValueChange = { offsetText = it; offsetError = null },
            label = { Text("New offset in km") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            isError = offsetError != null,
            supportingText = { offsetError?.let { Text(it) } },
            enabled = !editingBlocked
        )
        Button(
            enabled = !editingBlocked,
            onClick = {
                val value = offsetText.toDoubleOrNull()
                if (value == null || value < 0) {
                    offsetError = "Enter a number ≥ 0"
                } else {
                    scope.launch {
                        withContext(Dispatchers.IO) { db.setOffsetKm(value) }
                        offsetText = ""
                        refresh++
                        notice = "Offset saved"
                    }
                }
            }
        ) { Text("Save offset") }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Keep screen on while tracking", modifier = Modifier.weight(1f))
            Switch(
                checked = keepScreenOn,
                onCheckedChange = {
                    keepScreenOn = it
                    prefs.edit().putBoolean("keep_screen_on", it).apply()
                }
            )
        }

        HorizontalDivider()
        Text("Recent trips", style = MaterialTheme.typography.titleMedium)
        if (loaded.trips.isEmpty()) Text("No finished trips yet",
            style = MaterialTheme.typography.bodySmall)
        loaded.trips.forEach { trip ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "%s  %.1f km  avg %.0f  top %.0f".format(
                        dateFmt.format(trip.startedAt), trip.km, trip.avg, trip.topSpeed
                    ), modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { db.deleteTrip(trip.id) }
                        refresh++
                    }
                }) { Text("Delete") }
            }
        }

        HorizontalDivider()
        Text("Backup", style = MaterialTheme.typography.titleMedium)
        Text("Export before uninstalling or clearing app data — uninstalling deletes the database.",
            style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                scope.launch {
                    exporter.csv = withContext(Dispatchers.IO) { db.exportTripsCsv() }
                    exportLauncher.launch("bikemeter-trips.csv")
                }
            }) { Text("Export trips CSV") }
            OutlinedButton(onClick = {
                scope.launch {
                    exporter.csv = withContext(Dispatchers.IO) { db.exportFillsCsv() }
                    exportLauncher.launch("bikemeter-fills.csv")
                }
            }) { Text("Export fills CSV") }
        }
    }
}
