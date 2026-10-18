package com.easylog.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "EasyLog_MainActivity"
        var instance: MainActivity? = null
    }

    private lateinit var webView: WebView
    private var isPageLoaded = false
    private var pendingLaunchDevice: String? = null
    private var pendingLaunchAddress: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineLocationGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
        val btConnectGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions[Manifest.permission.BLUETOOTH_CONNECT] ?: false
        } else true

        if (fineLocationGranted && cameraGranted && btConnectGranted) {
            Toast.makeText(this, "EasyLog permissions active for Camera, Bluetooth, and GPS", Toast.LENGTH_SHORT).show()
        }

        // On Android 10+ (API 29+), request background location if fine location was granted
        if (fineLocationGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Log.i(TAG, "Background location permission granted.")
        }
    }

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val uris = when {
            data?.clipData != null -> {
                val count = data.clipData!!.itemCount
                Array(count) { i -> data.clipData!!.getItemAt(i).uri }
            }
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        fileChooserCallback?.onReceiveValue(uris)
        fileChooserCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this

        // Enable execution and display over lock screen (hands-off, in-pocket UX)
        wakeAndDismissLockscreen()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.setGeolocationEnabled(true)
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT

            webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, true, false)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    runOnUiThread {
                        request?.grant(request.resources)
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = filePathCallback

                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "image/*"
                    }
                    try {
                        fileChooserLauncher.launch(intent)
                    } catch (e: Exception) {
                        fileChooserCallback = null
                        return false
                    }
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isPageLoaded = true
                    injectNativeBridge()

                    // If a Bluetooth connection launched the activity, dispatch it now
                    if (pendingLaunchDevice != null) {
                        notifyJsBluetoothConnected(pendingLaunchDevice!!, pendingLaunchAddress ?: "")
                        pendingLaunchDevice = null
                        pendingLaunchAddress = null
                    }
                }
            }

            // Expose Native Android API to JavaScript via window.AndroidBridge
            addJavascriptInterface(AndroidWebInterface(this@MainActivity), "AndroidBridge")
        }

        setContentView(webView)
        requestRequiredPermissions()

        handleIntent(intent)

        // Point to the deployed web app or local assets
        webView.loadUrl("https://easylog.app/")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        wakeAndDismissLockscreen()
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.getStringExtra("action") ?: intent.action
        val device = intent.getStringExtra("device")
        val macAddress = intent.getStringExtra("macAddress") ?: ""

        if (action == "bluetooth_start" && !device.isNullOrEmpty()) {
            if (isPageLoaded) {
                notifyJsBluetoothConnected(device, macAddress)
            } else {
                pendingLaunchDevice = device
                pendingLaunchAddress = macAddress
            }
        }
    }

    private fun wakeAndDismissLockscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            keyguardManager?.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                android.view.WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    fun notifyJsBluetoothConnected(deviceName: String, deviceAddress: String = "") {
        val safeName = deviceName.replace("'", "\\'")
        val safeAddress = deviceAddress.replace("'", "\\'")
        webView.evaluateJavascript(
            """
            (function() {
                if (window.EasyLogNative && typeof window.EasyLogNative.onBluetoothConnected === 'function') {
                    window.EasyLogNative.onBluetoothConnected('$safeName', null, '$safeAddress');
                } else {
                    window.dispatchEvent(new CustomEvent('android_bluetooth_connected', { detail: { device: '$safeName', macAddress: '$safeAddress' } }));
                }
            })();
            """.trimIndent(),
            null
        )
    }

    fun notifyJsBluetoothDisconnected() {
        webView.evaluateJavascript(
            """
            (function() {
                if (window.EasyLogNative && typeof window.EasyLogNative.onBluetoothDisconnected === 'function') {
                    window.EasyLogNative.onBluetoothDisconnected();
                } else {
                    window.dispatchEvent(new CustomEvent('android_bluetooth_disconnected'));
                }
            })();
            """.trimIndent(),
            null
        )
    }

    private fun injectNativeBridge() {
        webView.evaluateJavascript(
            """
            window.isAndroidNativeApp = true;
            """.trimIndent(),
            null
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
    }

    /**
     * Native Bridge methods callable from React/TypeScript: window.AndroidBridge.*
     */
    class AndroidWebInterface(private val context: Context) {

        @JavascriptInterface
        fun isNative(): Boolean = true

        @JavascriptInterface
        fun syncPreferences(carName: String, vehicleRego: String, passengerMode: Boolean) {
            val prefs = context.getSharedPreferences(CarBluetoothReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(CarBluetoothReceiver.KEY_PAIRED_CAR_NAME, carName)
                .putString(CarBluetoothReceiver.KEY_VEHICLE_REGO, vehicleRego)
                .putBoolean(CarBluetoothReceiver.KEY_PASSENGER_MODE, passengerMode)
                .apply()
        }

        @JavascriptInterface
        fun getPairedDevices(): String {
            return try {
                val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = bluetoothManager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
                val bonded = adapter?.bondedDevices ?: emptySet()
                val list = JSONArray()
                for (dev in bonded) {
                    val obj = JSONObject()
                    val devName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !dev.alias.isNullOrEmpty()) {
                        dev.alias
                    } else {
                        dev.name ?: "Bluetooth Device"
                    }
                    obj.put("name", devName)
                    obj.put("macAddress", dev.address ?: "")
                    list.put(obj)
                }
                list.toString()
            } catch (e: SecurityException) {
                "[]"
            } catch (e: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun getActiveConnectedDevice(): String {
            return try {
                // 1. Check if EasyLogTrackingService is already actively tracking a connected device
                if (EasyLogTrackingService.isTrackingActive && EasyLogTrackingService.currentConnectedDeviceName.isNotEmpty()) {
                    val obj = JSONObject().apply {
                        put("name", EasyLogTrackingService.currentConnectedDeviceName)
                        put("macAddress", EasyLogTrackingService.currentConnectedDeviceMac)
                    }
                    return obj.toString()
                }

                // 2. Check SharedPreferences for active Bluetooth connection state
                val prefs = context.getSharedPreferences(CarBluetoothReceiver.PREFS_NAME, Context.MODE_PRIVATE)
                val isConnected = prefs.getBoolean("is_bluetooth_connected", false)
                val lastDev = prefs.getString("last_connected_device_name", "")
                val lastMac = prefs.getString("last_connected_device_mac", "")
                if (isConnected && !lastDev.isNullOrEmpty()) {
                    val obj = JSONObject().apply {
                        put("name", lastDev)
                        put("macAddress", lastMac ?: "")
                    }
                    return obj.toString()
                }

                "{}"
            } catch (e: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun getTrackedDistanceKm(): Double {
            return EasyLogTrackingService.currentDistanceKm
        }

        @JavascriptInterface
        fun isTripActive(): Boolean {
            return EasyLogTrackingService.isTrackingActive
        }

        @JavascriptInterface
        fun getCompletedNativeTrips(): String {
            val prefs = context.getSharedPreferences(EasyLogTrackingService.PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(EasyLogTrackingService.KEY_COMPLETED_TRIPS, "[]") ?: "[]"
        }

        @JavascriptInterface
        fun clearCompletedNativeTrips() {
            val prefs = context.getSharedPreferences(EasyLogTrackingService.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(EasyLogTrackingService.KEY_COMPLETED_TRIPS).apply()
        }

        /**
         * Resolves exact street address synchronously/on-demand via native Google Play Services Geocoder
         */
        @JavascriptInterface
        fun reverseGeocode(lat: Double, lon: Double): String {
            if (lat == 0.0 && lon == 0.0) return ""
            return try {
                val geocoder = Geocoder(context, Locale.getDefault())
                @Suppress("DEPRECATION")
                val list: List<Address>? = geocoder.getFromLocation(lat, lon, 1)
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

                    when {
                        street.isNotEmpty() && suburb.isNotEmpty() -> "$street, $suburb $state".trim()
                        street.isNotEmpty() -> "$street, $state".trim()
                        !addr.getAddressLine(0).isNullOrEmpty() -> addr.getAddressLine(0)
                        suburb.isNotEmpty() -> "$suburb, $state".trim()
                        else -> ""
                    }
                } else {
                    ""
                }
            } catch (e: Exception) {
                ""
            }
        }
    }
}
