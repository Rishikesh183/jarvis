package com.jarvis.mobile

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** A laptop this phone has been paired with. */
data class PairedDevice(
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
) {
    val url: String get() = "http://$host:$port"

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("host", host)
        put("port", port)
        put("token", token)
    }

    companion object {
        fun fromJson(json: JSONObject): PairedDevice? = runCatching {
            PairedDevice(
                name = json.getString("name"),
                host = json.getString("host"),
                port = json.getInt("port"),
                token = json.getString("token"),
            )
        }.getOrNull()
    }
}

// The laptops this phone knows about.
//
// Replaces a single hardcoded URL and token compiled into the app. That
// worked for exactly one machine and meant a rebuild to change anything —
// the address comes from DHCP and moves on its own, so "rebuild the app"
// was the fix for a router handing out a different number.
//
// Tokens live here because they have to: the phone needs them on every
// call. They're in the app's private storage, which other apps can't read
// on a non-rooted device.
object DeviceStore {
    private const val TAG = "JarvisDevices"
    private const val PREFS = "jarvis_paired_devices"
    private const val KEY_DEVICES = "devices"
    private const val KEY_DEFAULT = "default"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<PairedDevice> {
        val raw = prefs(context).getString(KEY_DEVICES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { PairedDevice.fromJson(array.getJSONObject(it)) }
        }.getOrElse {
            Log.e(TAG, "couldn't read paired devices", it)
            emptyList()
        }
    }

    private fun save(context: Context, devices: List<PairedDevice>) {
        val array = JSONArray().apply { devices.forEach { put(it.toJson()) } }
        prefs(context).edit().putString(KEY_DEVICES, array.toString()).apply()
    }

    /** Adds or replaces a device, and makes it the default — pairing
     * something is a strong signal it's the one you want to use. */
    fun add(context: Context, device: PairedDevice) {
        save(context, all(context).filter { !it.name.equals(device.name, true) } + device)
        setDefault(context, device.name)
        Log.d(TAG, "paired: ${device.name} at ${device.url}")
    }

    fun remove(context: Context, name: String) {
        save(context, all(context).filter { !it.name.equals(name, true) })
        if (defaultName(context).equals(name, true)) {
            prefs(context).edit().remove(KEY_DEFAULT).apply()
        }
    }

    fun setDefault(context: Context, name: String) {
        prefs(context).edit().putString(KEY_DEFAULT, name).apply()
    }

    private fun defaultName(context: Context): String? =
        prefs(context).getString(KEY_DEFAULT, null)

    /** The device a command means.
     *
     * With no name, the default. With one, matched loosely — it arrives by
     * speech ("my work laptop"), so it won't be spelled the way the machine
     * spells itself. */
    fun resolve(context: Context, spokenName: String? = null): PairedDevice? {
        val devices = all(context)
        if (devices.isEmpty()) return fromBuildConfig()

        if (!spokenName.isNullOrBlank()) {
            val needle = normalize(spokenName)
            devices.firstOrNull { normalize(it.name) == needle }?.let { return it }
            devices.firstOrNull {
                normalize(it.name).contains(needle) || needle.contains(normalize(it.name))
            }?.let { return it }
            // Named something we don't have: better to say so than to act
            // on the wrong machine.
            return null
        }

        val preferred = defaultName(context)
        return devices.firstOrNull { it.name.equals(preferred, true) } ?: devices.first()
    }

    /** The build-time laptop, for anyone already set up that way. Kept so
     * an existing install keeps working without re-pairing. */
    private fun fromBuildConfig(): PairedDevice? {
        val url = BuildConfig.LAPTOP_AGENT_URL.trimEnd('/')
        val token = BuildConfig.LAPTOP_AGENT_TOKEN
        if (url.isBlank() || token.isBlank()) return null
        val withoutScheme = url.substringAfter("://")
        val host = withoutScheme.substringBefore(":")
        val port = withoutScheme.substringAfter(":", "8765").toIntOrNull() ?: 8765
        return PairedDevice("laptop", host, port, token)
    }
}
