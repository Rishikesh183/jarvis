package com.jarvis.mobile

import android.bluetooth.BluetoothManager
import android.content.Context
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log

/** One switchable phone feature: what we call it, what the user might call
 * it, and what the Quick Settings tile is labelled. */
data class Feature(
    val id: String,
    val spokenAliases: List<String>,
    val tileLabels: List<String>,
)

// Turning phone features on and off. Two mechanisms, and which one applies
// is not a style choice — it's what Android still permits:
//
//  - Torch has a real API (CameraManager.setTorchMode, API 23+, no
//    permission), so it's done directly. Instant and can't miss.
//  - Wi-Fi, Bluetooth, mobile data, airplane mode: every programmatic
//    setter was removed or locked to system apps (setWifiEnabled is a
//    no-op from Android 10, BluetoothAdapter.enable() from API 33).
//    Tapping the Quick Settings tile is the only route left for a normal
//    app, so that's the fallback — driven through accessibility, exactly
//    as a person would.
//
// READING state is the part that makes this safe: a tile tap is a toggle,
// not a "set to on", so "turn on Bluetooth" when it's already on would
// switch it OFF. Wherever the state is readable we check first and do
// nothing if it already matches.
object SystemToggles {
    private const val TAG = "JarvisToggles"

    val FEATURES = listOf(
        Feature("torch", listOf("flashlight", "torch", "flash light", "light", "flash"), listOf("Flashlight", "Torch")),
        Feature("wifi", listOf("wifi", "wi-fi", "wi fi", "wireless", "internet"), listOf("Wi-Fi", "WiFi", "Wlan")),
        Feature("bluetooth", listOf("bluetooth", "blue tooth"), listOf("Bluetooth")),
        Feature("mobiledata", listOf("mobile data", "cellular data", "data", "mobile network"), listOf("Mobile data", "Data")),
        Feature("airplane", listOf("airplane mode", "aeroplane mode", "flight mode", "airplane"), listOf("Airplane mode", "Flight mode")),
        Feature("dnd", listOf("do not disturb", "dnd", "silent mode"), listOf("Do not disturb", "Mute")),
        Feature("location", listOf("location", "gps"), listOf("Location", "GPS")),
        Feature("rotation", listOf("auto rotate", "rotation", "auto rotation", "screen rotation"), listOf("Auto rotate", "Portrait", "Rotation")),
        Feature("hotspot", listOf("hotspot", "mobile hotspot", "tethering"), listOf("Mobile Hotspot", "Hotspot")),
    )

    /** The Settings page that owns this feature's master switch, or null
     * when it has no public one.
     *
     * This is the primary route, not a fallback. A Settings page is an
     * ordinary window with an ordinary Switch: readable, state-checkable,
     * verifiable afterwards. The Quick Settings shade is a SystemUI overlay
     * that rootInActiveWindow doesn't even return, and whose tiles report
     * their state only in prose. */
    fun settingsAction(feature: Feature): String? = when (feature.id) {
        "wifi" -> Settings.ACTION_WIFI_SETTINGS
        "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
        "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
        "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        "mobiledata" -> Settings.ACTION_DATA_ROAMING_SETTINGS
        // Torch has a direct API; DND, rotation and hotspot have no stable
        // public page with a master switch, so they stay on the tile route.
        else -> null
    }

    /** Maps whatever the user said onto a known feature. Longest alias
     * first, so "mobile data" wins over the bare "data" it contains. */
    fun resolve(spoken: String): Feature? {
        val s = spoken.lowercase()
        return FEATURES
            .flatMap { f -> f.spokenAliases.map { alias -> f to alias } }
            .sortedByDescending { it.second.length }
            .firstOrNull { (_, alias) -> alias in s }
            ?.first
    }

    // Kept in step by a torch callback rather than assumed from our own
    // writes — the user (or another app) can toggle the torch behind our
    // back, and a stale cached flag would make "turn it off" a no-op.
    private var torchOn: Boolean? = null
    private var torchCallbackRegistered = false

    private fun cameraManager(context: Context) =
        context.getSystemService(CameraManager::class.java)

    private fun ensureTorchCallback(context: Context) {
        if (torchCallbackRegistered) return
        val manager = cameraManager(context) ?: return
        runCatching {
            manager.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    torchOn = enabled
                }
                override fun onTorchModeUnavailable(cameraId: String) {
                    torchOn = null
                }
            }, null)
            torchCallbackRegistered = true
        }.onFailure { Log.e(TAG, "torch callback registration failed", it) }
    }

    /** The id of a camera that actually has a flash — usually the back one,
     * but never assume index 0. */
    private fun flashCameraId(context: Context): String? {
        val manager = cameraManager(context) ?: return null
        return runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    /** True if the torch was actually switched. */
    fun setTorch(context: Context, on: Boolean): Boolean {
        ensureTorchCallback(context)
        val manager = cameraManager(context) ?: return false
        val id = flashCameraId(context) ?: run {
            Log.e(TAG, "no camera with a flash on this device")
            return false
        }
        return runCatching {
            manager.setTorchMode(id, on)
            torchOn = on
            true
        }.getOrElse {
            Log.e(TAG, "setTorchMode failed", it)
            false
        }
    }

    /** Current on/off state, or null when Android won't tell a normal app.
     * Null means "toggle blind", which is why it's distinguished from false
     * rather than defaulting to it. */
    @android.annotation.SuppressLint("MissingPermission")
    fun currentState(context: Context, feature: Feature): Boolean? = runCatching {
        when (feature.id) {
            "torch" -> { ensureTorchCallback(context); torchOn }
            // Reading Wi-Fi state is still allowed (ACCESS_WIFI_STATE);
            // only the setter was taken away.
            "wifi" -> context.getSystemService(WifiManager::class.java)?.isWifiEnabled
            "bluetooth" -> context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
            "airplane" -> Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
            "rotation" -> Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
            // isLocationEnabled is API 28+; below that there's no clean
            // reader, so it falls through to an unknown state.
            "location" -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                context.getSystemService(LocationManager::class.java)?.isLocationEnabled
            } else null
            "dnd" -> context.getSystemService(android.app.NotificationManager::class.java)
                ?.currentInterruptionFilter
                ?.let { it != android.app.NotificationManager.INTERRUPTION_FILTER_ALL }
            // Mobile data and hotspot have no reader available to a normal
            // app at all.
            else -> null
        }
    }.getOrNull()
}
