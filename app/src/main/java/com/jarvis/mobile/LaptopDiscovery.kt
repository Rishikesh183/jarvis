package com.jarvis.mobile

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** A laptop that answered a discovery broadcast. Not yet trusted — it has
 * told us its name, nothing more. */
data class FoundLaptop(val name: String, val host: String, val port: Int)

// Finding laptops on the wifi, and asking one for access.
//
// Discovery is a UDP broadcast: the phone shouts, agents answer with a name
// and a port. It grants nothing — an answer is no more than proof that
// something is listening, which anyone could learn by scanning the subnet.
//
// Getting the token needs pairing, and pairing needs a person at the
// laptop: they click Allow on a dialog and read back the six digits it
// shows. That's what separates "I can see your laptop" from "I can drive
// your laptop", and why the two are different steps.
object LaptopDiscovery {
    private const val TAG = "JarvisDiscovery"
    private const val DISCOVERY_PORT = 8766
    private const val MAGIC = "JARVIS-DISCOVER"

    // Long enough for every machine on a home network to answer, short
    // enough to feel like a scan rather than a wait.
    private const val LISTEN_MS = 2500

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /** Broadcasts, then collects whatever answers. */
    suspend fun scan(context: Context): List<FoundLaptop> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, FoundLaptop>()

        // Android drops multicast and some broadcast traffic while the wifi
        // chip is asleep. Without this lock the broadcast goes out and the
        // replies are quietly discarded.
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("jarvis-discovery")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 400

                val payload = MAGIC.toByteArray()
                // Both the global broadcast address and the subnet's own:
                // some routers pass one and not the other.
                for (target in broadcastTargets(context)) {
                    runCatching {
                        socket.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                    }.onFailure { Log.d(TAG, "broadcast to $target failed: ${it.message}") }
                }

                val deadline = System.currentTimeMillis() + LISTEN_MS
                val buffer = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    val got = runCatching { socket.receive(packet); true }.getOrElse { false }
                    if (!got) continue

                    runCatching {
                        val json = JSONObject(String(packet.data, 0, packet.length))
                        val laptop = FoundLaptop(
                            name = json.getString("name"),
                            host = packet.address.hostAddress ?: return@runCatching,
                            port = json.optInt("port", 8765),
                        )
                        found[laptop.host] = laptop
                        Log.d(TAG, "found ${laptop.name} at ${laptop.host}:${laptop.port}")
                    }
                }
            }
        } finally {
            runCatching { lock?.release() }
        }
        found.values.toList()
    }

    private fun broadcastTargets(context: Context): List<InetAddress> {
        val targets = mutableListOf<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        // The subnet broadcast, derived from this phone's own address.
        runCatching {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val ip = wifi?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                val octets = intArrayOf(ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff)
                targets.add(InetAddress.getByName("${octets[0]}.${octets[1]}.${octets[2]}.255"))
            }
        }
        return targets
    }

    /** Asks a laptop to pair. Someone there must click Allow. */
    suspend fun requestPairing(laptop: FoundLaptop, phoneName: String): AgentReply =
        post(laptop, JSONObject().put("op", "pair_request").put("device", phoneName))

    /** Sends the code shown on the laptop. On success the token comes back
     * and the device is stored. */
    suspend fun confirmPairing(
        context: Context,
        laptop: FoundLaptop,
        code: String,
    ): AgentReply {
        val reply = post(laptop, JSONObject().put("op", "pair_confirm").put("code", code))
        if (reply.ok && reply.token != null) {
            DeviceStore.add(
                context,
                PairedDevice(
                    name = reply.name ?: laptop.name,
                    host = laptop.host,
                    port = laptop.port,
                    token = reply.token,
                ),
            )
        }
        return reply
    }

    private suspend fun post(laptop: FoundLaptop, body: JSONObject): AgentReply =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("http://${laptop.host}:${laptop.port}")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    val json = JSONObject(response.body?.string().orEmpty())
                    AgentReply(
                        ok = json.optBoolean("ok", false),
                        output = json.optString("output"),
                        token = json.optString("token").takeIf { it.isNotBlank() },
                        name = json.optString("name").takeIf { it.isNotBlank() },
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "pairing call failed", e)
                AgentReply(false, "I couldn't reach that laptop")
            }
        }
}
