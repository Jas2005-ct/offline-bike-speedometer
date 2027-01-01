package com.example.bikemeter

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

data class Ride(
    val running: Boolean = false,
    val paused: Boolean = false,
    val speed: Double = 0.0,      // km/h, smoothed
    val top: Double = 0.0,        // km/h
    val metres: Double = 0.0,
    val movingMs: Long = 0,
    val gpsOk: Boolean = false,
    val accuracyMeters: Float? = null,
    val activeTripId: Long = 0
) {
    val km get() = metres / 1000
    val avg get() = if (movingMs > 0) km / (movingMs / 3_600_000.0) else 0.0
}

object Tracker {
    val ride = MutableStateFlow(Ride())
}

class TrackingService : Service() {

    companion object {
        const val ACTION_START = "com.example.bikemeter.START"
        const val ACTION_PAUSE = "com.example.bikemeter.PAUSE"
        const val ACTION_RESUME = "com.example.bikemeter.RESUME"
        const val ACTION_STOP = "com.example.bikemeter.STOP"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "ride"
        private const val MAX_PLAUSIBLE_MPS = 70f      // 252 km/h segment check
        private const val MAX_GAP_MS = 10_000L         // longer gaps resync, don't count
        private const val CHECKPOINT_METRES = 500.0
        private const val CHECKPOINT_MS = 30_000L
    }

    private val db by lazy { Db.getInstance(this) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var last: Location? = null
    private var started = false
    private var finalized = false
    private var smoothedKmh = 0.0
    private var checkpointMetres = 0.0
    private var checkpointAtElapsedMs = 0L
    private var notifiedAtElapsedMs = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val r = Tracker.ride.value
            if (!r.running || r.paused) return
            // ignore weak GPS readings (do not move `last`, gap logic resyncs later)
            if (!loc.hasAccuracy() || loc.accuracy > 20f) {
                Tracker.ride.value = r.copy(gpsOk = false, speed = 0.0, accuracyMeters = null)
                return
            }
            val rawKmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
            smoothedKmh = smoothedKmh * 0.65 + rawKmh * 0.35
            val moving = smoothedKmh > 3

            val prev = last
            var metres = r.metres
            var ms = r.movingMs
            var accepted = false
            if (moving && prev != null) {
                val dtMs = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1_000_000
                val segment = prev.distanceTo(loc)
                val plausible = dtMs in 1..MAX_GAP_MS &&
                    segment >= 2f &&
                    segment / (dtMs / 1000f) <= MAX_PLAUSIBLE_MPS
                if (plausible) {
                    metres += segment
                    ms += dtMs
                    accepted = true
                }
                // gap / teleport / jitter: segment not counted, `last` resyncs below
            }
            last = loc
            Tracker.ride.value = r.copy(
                speed = if (moving) smoothedKmh else 0.0,
                top = if (moving && (accepted || prev == null)) maxOf(r.top, smoothedKmh) else r.top,
                metres = metres,
                movingMs = ms,
                gpsOk = true,
                accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else null
            )
            if (accepted) maybeCheckpoint(force = false)
            maybeNotify()
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {
            Tracker.ride.value = Tracker.ride.value.copy(
                gpsOk = false,
                speed = 0.0,
                accuracyMeters = null
            )
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> pauseRide()
            ACTION_RESUME -> resumeRide()
            ACTION_STOP -> finishRide()
            else -> startRide(restarted = intent == null) // ACTION_START, or null on sticky restart
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startRide(restarted: Boolean) {
        if (started) {           // already tracking: a second START means resume
            if (Tracker.ride.value.paused) resumeRide()
            return
        }
        // Sticky restart (null intent) with no checkpointed trip to restore:
        // nothing to resume, so don't haunt the user with a foreground service.
        val active = db.activeTrip()
        if (restarted && active == null) {
            stopSelf()
            return
        }
        started = true
        finalized = false

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Ride tracking", NotificationManager.IMPORTANCE_LOW)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        val trip = active ?: db.getOrCreateActiveTrip()
        checkpointMetres = trip.km * 1000
        checkpointAtElapsedMs = SystemClock.elapsedRealtime()
        notifiedAtElapsedMs = 0L
        smoothedKmh = 0.0
        last = null
        Tracker.ride.value = Ride(
            running = true,
            top = trip.topSpeed,
            metres = trip.km * 1000,
            movingMs = trip.movingMs,
            activeTripId = trip.id
        )
        getSystemService(LocationManager::class.java)
            .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener)
        updateNotification()
    }

    private fun pauseRide() {
        val r = Tracker.ride.value
        if (!started || !r.running || r.paused) return
        checkpoint(force = true)
        last = null               // no segment counted across a pause
        smoothedKmh = 0.0
        Tracker.ride.value = r.copy(paused = true, speed = 0.0)
        updateNotification()
    }

    private fun resumeRide() {
        val r = Tracker.ride.value
        if (!started || !r.running || !r.paused) return
        last = null
        smoothedKmh = 0.0
        checkpointAtElapsedMs = SystemClock.elapsedRealtime()
        Tracker.ride.value = r.copy(paused = false)
        updateNotification()
    }

    private fun finishRide() {
        if (finalized) return
        finalized = true
        val r = Tracker.ride.value
        if (r.activeTripId != 0L) {
            ioExecutor.execute {
                if (r.metres > 50) db.finishTrip(r.activeTripId, r.km, r.movingMs, r.top)
                else db.discardTrip(r.activeTripId)   // too short to be a real trip
            }
        }
        Tracker.ride.value = r.copy(
            running = false,
            paused = false,
            speed = 0.0,
            accuracyMeters = null
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun maybeCheckpoint(force: Boolean) {
        val r = Tracker.ride.value
        val now = SystemClock.elapsedRealtime()
        if (force || r.metres - checkpointMetres >= CHECKPOINT_METRES ||
            now - checkpointAtElapsedMs >= CHECKPOINT_MS
        ) checkpoint(force)
    }

    private fun checkpoint(force: Boolean) {
        val r = Tracker.ride.value
        if (r.activeTripId == 0L) return
        val km = r.km
        val movingMs = r.movingMs
        val top = r.top
        ioExecutor.execute {
            db.checkpointTrip(r.activeTripId, km, movingMs, top)
        }
        checkpointMetres = r.metres
        checkpointAtElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun maybeNotify() {
        val now = SystemClock.elapsedRealtime()
        if (now - notifiedAtElapsedMs >= 5_000L) updateNotification()
    }

    private fun updateNotification() {
        notifiedAtElapsedMs = SystemClock.elapsedRealtime()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode, Intent(this, TrackingService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val r = Tracker.ride.value
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            r.paused -> "Paused · %.2f km".format(r.km)
            r.running && r.gpsOk -> "%.0f km/h · %.2f km".format(r.speed, r.km)
            else -> "Waiting for GPS…"
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("BikeMeter is tracking")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stop), "Stop",
                    serviceIntent(ACTION_STOP, 2)
                ).build()
            )
        if (r.running) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(
                        this,
                        if (r.paused) android.R.drawable.ic_media_play
                        else android.R.drawable.ic_media_pause
                    ),
                    if (r.paused) "Resume" else "Pause",
                    serviceIntent(if (r.paused) ACTION_RESUME else ACTION_PAUSE, 1)
                ).build()
            )
        }
        return builder.build()
    }

    override fun onDestroy() {
        getSystemService(LocationManager::class.java).removeUpdates(listener)
        if (started && !finalized) {
            // Destroyed unexpectedly: checkpoint, do NOT finish — the ride is
            // recovered on next launch (§6 recovery card) or sticky restart.
            checkpoint(force = true)
            val r = Tracker.ride.value
            Tracker.ride.value = r.copy(
                running = false,
                paused = false,
                speed = 0.0,
                accuracyMeters = null
            )
        }
        ioExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
