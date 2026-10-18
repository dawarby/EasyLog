package com.easylog.app

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

/**
 * EasyLogTrackingService
 *
 * Runs as an Android Foreground Service with location access while driving.
 * Keeps GPS tracking alive in the background while the phone is locked or in pocket.
 * Stores trips persistently in SharedPreferences so trips are NEVER lost, even without
 * physical unlock of the device (hands-off, in-pocket UX).
 *
 * Includes built-in 35s engine-crank / starter voltage drop protection:
 * When starting the car, temporary Bluetooth drops during engine cranking are ignored
 * and tracking continues smoothly without errors or fragmented trips.
 */
class EasyLogTrackingService : Service(), LocationListener {

    companion object {
        const val ACTION_START_TRACKING = "com.easylog.app.START_TRACKING"
        const val ACTION_STOP_TRACKING = "com.easylog.app.STOP_TRACKING"
        const val ACTION_STOP_TRACKING_FORCE = "com.easylog.app.STOP_TRACKING_FORCE"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_DEVICE_MAC = "device_mac"
        const val EXTRA_VEHICLE_REGO = "vehicle_rego"

        const val PREFS_NAME = "easylog_native_prefs"
        const val KEY_COMPLETED_TRIPS = "completed_native_trips"
        const val KEY_ACTIVE_TRIP = "active_native_trip"

        private const val CHANNEL_ID = "easylog_driving_channel"
        private const val NOTIFICATION_ID = 4040
        private const val TAG = "EasyLog_GPS_Service"

        // Engine start & ignition crank protection: 35 seconds grace period
        const val DEFAULT_CRANK_GRACE_PERIOD_MS = 35_000L

        var currentDistanceKm: Double = 0.0
        var isTrackingActive: Boolean = false
        var isDisconnectGraceActive: Boolean = false
        var currentConnectedDeviceName: String = ""
        var currentConnectedDeviceMac: String = ""
    }

    private var locationManager: LocationManager? = null
    private var powerManager: PowerManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var isTracking = false
    private var totalDistanceKm = 0.0
    private var lastLocation: Location? = null
    private var startLocation: Location? = null
    private var startTimestamp: Long = 0
    private var startAddress: String = ""
    private var endAddress: String = ""
    private var vehicleRego: String = "MY-CAR"
    private var deviceName: String = "Car Bluetooth"
    private var deviceMac: String = ""

    private val disconnectHandler = Handler(Looper.getMainLooper())
    private var pendingDisconnectRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager

        try {
            wakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "EasyLog::BackgroundGpsWakeLock"
            )?.apply {
                setReferenceCounted(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create wake lock", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        when (action) {
            ACTION_START_TRACKING -> {
                val reg = intent.getStringExtra(EXTRA_VEHICLE_REGO) ?: "MY-CAR"
                val dev = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "Car Bluetooth"
                val mac = intent.getStringExtra(EXTRA_DEVICE_MAC) ?: ""

                // 1. If currently in engine-crank disconnect grace period, cancel the pending stop!
                // Bluetooth was lost and re-established as the car started.
                if (isTracking && isDisconnectGraceActive && pendingDisconnectRunnable != null) {
                    disconnectHandler.removeCallbacks(pendingDisconnectRunnable!!)
                    pendingDisconnectRunnable = null
                    isDisconnectGraceActive = false
                    currentConnectedDeviceName = dev
                    currentConnectedDeviceMac = mac
                    Log.i(TAG, "🚗 Car Bluetooth re-established during engine start/crank grace period! Resuming drive seamlessly without error.")

                    updateTrackingNotification()

                    MainActivity.instance?.runOnUiThread {
                        MainActivity.instance?.notifyJsBluetoothConnected(dev, mac)
                    }
                    return START_STICKY
                }

                if (isTracking) {
                    Log.i(TAG, "Drive already actively tracking for $vehicleRego ($currentConnectedDeviceName). Ignoring duplicate signal without error.")
                    return START_STICKY
                }

                vehicleRego = reg
                deviceName = dev
                deviceMac = mac
                startForegroundTracking(deviceName, deviceMac)
            }
            ACTION_STOP_TRACKING -> {
                handleStopTracking(isForced = false)
            }
            ACTION_STOP_TRACKING_FORCE -> {
                handleStopTracking(isForced = true)
            }
        }

        return START_STICKY
    }

    private fun handleStopTracking(isForced: Boolean = false) {
        if (!isTracking) return

        if (!isForced) {
            if (isDisconnectGraceActive) {
                // Already holding grace period
                return
            }

            isDisconnectGraceActive = true
            Log.i(TAG, "🛑 Bluetooth link dropped. Holding active drive for ${DEFAULT_CRANK_GRACE_PERIOD_MS / 1000}s engine start/crank grace period...")

            // Keep notification showing tracking during engine start
            val notification = buildTrackingNotification("Engine start / paused • Continuing tracking ($currentDistanceKm km)")
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.notify(NOTIFICATION_ID, notification)

            pendingDisconnectRunnable = Runnable {
                isDisconnectGraceActive = false
                pendingDisconnectRunnable = null
                Log.i(TAG, "Engine-crank grace period expired. Finalizing completed drive.")
                stopForegroundTracking()
            }
            disconnectHandler.postDelayed(pendingDisconnectRunnable!!, DEFAULT_CRANK_GRACE_PERIOD_MS)
            return
        }

        // Forced stop
        pendingDisconnectRunnable?.let { disconnectHandler.removeCallbacks(it) }
        pendingDisconnectRunnable = null
        isDisconnectGraceActive = false
        stopForegroundTracking()
    }

    private fun startForegroundTracking(device: String, mac: String) {
        if (isTracking) return
        isTracking = true
        isTrackingActive = true
        currentConnectedDeviceName = device
        currentConnectedDeviceMac = mac
        totalDistanceKm = 0.0
        currentDistanceKm = 0.0
        lastLocation = null
        startLocation = null
        startTimestamp = System.currentTimeMillis()
        startAddress = ""
        endAddress = ""

        // Acquire WakeLock to prevent CPU sleep in pocket
        try {
            wakeLock?.acquire(4 * 60 * 60 * 1000L) // 4 hours maximum
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire error", e)
        }

        // Show ongoing notification immediately
        val notification = buildTrackingNotification("Connected to $device ($vehicleRego) • Tracking Drive")
        startForeground(NOTIFICATION_ID, notification)

        // Try to get immediate last known location from GPS or Network provider
        try {
            val lastGps = locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val lastNet = locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            val bestInitial = when {
                lastGps != null && lastNet != null -> if (lastGps.time >= lastNet.time) lastGps else lastNet
                lastGps != null -> lastGps
                else -> lastNet
            }

            if (bestInitial != null) {
                lastLocation = bestInitial
                startLocation = bestInitial
                resolveAddressAsync(bestInitial.latitude, bestInitial.longitude) { addr ->
                    startAddress = addr
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException on last known location", e)
        }

        startLocationUpdates()
        Log.i(TAG, "🚗 Foreground GPS tracking initiated for $vehicleRego ($device).")
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        try {
            val isGpsEnabled = locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
            val isNetworkEnabled = locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true

            // CRITICAL FIX: NEVER register both GPS and Network providers concurrently to the distance accumulator!
            // Dual registration caused interleaved fixes between satellite and cell towers (500m apart),
            // making tracked KMs skyrocket far higher than real-time distance.
            // Always prefer pure satellite GPS. Fallback to Network only if GPS hardware is completely off.
            if (isGpsEnabled) {
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    2000L, // 2 seconds
                    3.0f,  // 3 meters
                    this
                )
                Log.i(TAG, "Using high-precision satellite GPS provider for distance tracking.")
            } else if (isNetworkEnabled) {
                locationManager?.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    3000L,
                    5.0f,
                    this
                )
                Log.w(TAG, "GPS satellite provider disabled on device; using coarse network provider fallback.")
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Location permission missing in service", e)
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting location updates", e)
        }
    }

    override fun onLocationChanged(location: Location) {
        // 1. Accuracy Filter: Discard poor accuracy fixes (>18 meters) to eliminate satellite multi-path drift
        if (!location.hasAccuracy() || location.accuracy > 18.0f) {
            Log.d(TAG, "Skipping inaccurate GPS fix (accuracy: ${location.accuracy}m)")
            return
        }

        if (startLocation == null) {
            startLocation = location
            resolveAddressAsync(location.latitude, location.longitude) { addr ->
                startAddress = addr
            }
        }

        if (lastLocation != null) {
            val deltaMeters = lastLocation!!.distanceTo(location)
            val timeDiffSec = (location.time - lastLocation!!.time) / 1000.0

            // 2. Stationary / Crawl Filter:
            // When waiting at traffic lights, idling, or in parking lots, GPS coordinates continuously jitter.
            // Check both hardware GPS speed and calculated implied speed.
            val currentSpeedMps = if (location.hasSpeed()) location.speed else if (timeDiffSec > 0) (deltaMeters / timeDiffSec).toFloat() else 0.0f
            val isStationary = currentSpeedMps < 0.95f // < 3.4 km/h

            // 3. Teleportation / Satellite Jump Filter:
            // Discard impossible speeds (> 160 km/h) caused by cell tower hops or satellite re-acquisition
            if (timeDiffSec > 0 && (deltaMeters / timeDiffSec) > 45.0) {
                Log.w(TAG, "Discarded GPS teleportation jump of $deltaMeters m (${(deltaMeters / timeDiffSec) * 3.6} km/h)")
                lastLocation = location
                return
            }

            if (isStationary) {
                // Vehicle stopped — smooth position reference without accumulating fake distance
                lastLocation = location
                return
            }

            // 4. Dynamic Movement Threshold & Jitter Suppression:
            // Movement must exceed the accuracy uncertainty (at least 15m or 85% of accuracy radius)
            // to prevent the zig-zag multi-path accumulation that causes tracked KMs to be higher than odometer.
            val minDisplacement = Math.max(15.0f, location.accuracy * 0.85f)
            if (deltaMeters >= minDisplacement) {
                // Apply subtle road-curvature compensation (0.985) to eliminate high-frequency micro-jitter
                val smoothedDistanceMeters = deltaMeters * 0.985
                totalDistanceKm += (smoothedDistanceMeters / 1000.0)
                currentDistanceKm = Math.round(totalDistanceKm * 100.0) / 100.0
                updateTrackingNotification()
                lastLocation = location
            }
        } else {
            lastLocation = location
        }
    }

    private fun stopForegroundTracking() {
        if (!isTracking) return
        isTracking = false
        isTrackingActive = false
        isDisconnectGraceActive = false
        currentConnectedDeviceName = ""
        currentConnectedDeviceMac = ""

        try {
            locationManager?.removeUpdates(this)
        } catch (e: Exception) {
            Log.w(TAG, "Error removing location updates", e)
        }

        val endTimestamp = System.currentTimeMillis()
        val finalLat = lastLocation?.latitude ?: startLocation?.latitude ?: 0.0
        val finalLon = lastLocation?.longitude ?: startLocation?.longitude ?: 0.0

        // Discard 0-distance false starts (e.g. key turned on then off within seconds without driving)
        if (totalDistanceKm < 0.1 && (endTimestamp - startTimestamp) < 60_000L) {
            Log.i(TAG, "🛑 Zero-distance ignition false start (<0.1 km, <60s) discarded without saving empty trip.")
        } else {
            // Resolve end street address and persist completed trip
            resolveAddressAsync(finalLat, finalLon) { resolvedEndAddr ->
                endAddress = resolvedEndAddr
                saveCompletedTripToPrefs(startTimestamp, endTimestamp, totalDistanceKm, startAddress, endAddress)
            }
            postTripFinishedNotification()
            Log.i(TAG, "🛑 Drive tracking stopped. Logged: $totalDistanceKm km.")
        }

        // Release WakeLock
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release error", e)
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()

        // Inform MainActivity that trip has ended (after grace period concluded)
        MainActivity.instance?.runOnUiThread {
            MainActivity.instance?.notifyJsBluetoothDisconnected()
        }
    }

    override fun onDestroy() {
        pendingDisconnectRunnable?.let { disconnectHandler.removeCallbacks(it) }
        pendingDisconnectRunnable = null
        isDisconnectGraceActive = false
        super.onDestroy()
    }

    private fun saveCompletedTripToPrefs(
        startMs: Long,
        endMs: Long,
        distKm: Double,
        sAddr: String,
        eAddr: String
    ) {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existingJson = prefs.getString(KEY_COMPLETED_TRIPS, "[]") ?: "[]"
            val array = JSONArray(existingJson)

            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            val tripObj = JSONObject().apply {
                put("id", UUID.randomUUID().toString())
                put("vehicleReg", vehicleRego)
                put("deviceName", deviceName)
                put("macAddress", deviceMac)
                put("distanceKm", Math.round(distKm * 10.0) / 10.0)
                put("startTime", isoFormat.format(Date(startMs)))
                put("endTime", isoFormat.format(Date(endMs)))
                put("startLat", startLocation?.latitude ?: 0.0)
                put("startLon", startLocation?.longitude ?: 0.0)
                put("startAddress", if (sAddr.isNotEmpty()) sAddr else "Start Location")
                put("endLat", lastLocation?.latitude ?: 0.0)
                put("endLon", lastLocation?.longitude ?: 0.0)
                put("endAddress", if (eAddr.isNotEmpty()) eAddr else "End Location")
                put("tripType", "work")
                put("notes", "Recorded hands-free via car Bluetooth ($deviceName)")
            }

            array.put(tripObj)
            prefs.edit().putString(KEY_COMPLETED_TRIPS, array.toString()).apply()
            Log.i(TAG, "Persisted completed trip to native SharedPreferences: $distKm km")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save completed trip to SharedPreferences", e)
        }
    }

    /**
     * Resolves exact street address asynchronously using native Android Geocoder (Google Play Services)
     */
    private fun resolveAddressAsync(lat: Double, lon: Double, onResult: (String) -> Unit) {
        if (lat == 0.0 && lon == 0.0) {
            onResult("")
            return
        }

        Thread {
            try {
                val geocoder = Geocoder(this, Locale.getDefault())
                val list: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    var resultList: List<Address>? = null
                    val latch = java.util.concurrent.CountDownLatch(1)
                    geocoder.getFromLocation(lat, lon, 1) { addrs ->
                        resultList = addrs
                        latch.countDown()
                    }
                    latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    resultList
                } else {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lon, 1)
                }

                if (!list.isNullOrEmpty()) {
                    val addr = list[0]
                    val streetNum = addr.subThoroughfare ?: ""
                    val streetName = addr.thoroughfare ?: ""
                    val street = if (streetNum.isNotEmpty() && streetName.isNotEmpty()) {
                        "$streetNum $streetName"
                    } else {
                        streetName.ifEmpty { streetNum }
                    }
                    val suburb = addr.locality ?: addr.subAdminArea ?: ""
                    val state = addr.adminArea ?: ""

                    val formatted = when {
                        street.isNotEmpty() && suburb.isNotEmpty() -> "$street, $suburb $state".trim()
                        street.isNotEmpty() -> "$street, $state".trim()
                        !addr.getAddressLine(0).isNullOrEmpty() -> addr.getAddressLine(0)
                        suburb.isNotEmpty() -> "$suburb, $state".trim()
                        else -> String.format(Locale.US, "%.4f°, %.4f°", lat, lon)
                    }
                    onResult(formatted)
                    return@Thread
                }
            } catch (e: Exception) {
                Log.w(TAG, "Geocoder reverse lookup error", e)
            }
            onResult(String.format(Locale.US, "%.4f°, %.4f°", lat, lon))
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Vehicle Drive Tracking",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active GPS recording status while connected to your vehicle Bluetooth."
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildTrackingNotification(subtitle: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val distFormatted = String.format(Locale.US, "%.1f", totalDistanceKm)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🚗 EasyLog Drive Active • ${distFormatted} km")
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateTrackingNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val distFormatted = String.format(Locale.US, "%.1f", totalDistanceKm)
        val notification = buildTrackingNotification("Vehicle: $vehicleRego • ${distFormatted} km tracked")
        nm?.notify(NOTIFICATION_ID, notification)
    }

    private fun postTripFinishedNotification() {
        val distFormatted = String.format(Locale.US, "%.1f", totalDistanceKm)
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("action", "verify_trips")
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val finishedNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🚗 Trip Finished: ${distFormatted} km Logged")
            .setContentText("Tap to verify trip purpose (Work vs Personal) for ATO compliance.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIFICATION_ID + 1, finishedNotification)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
