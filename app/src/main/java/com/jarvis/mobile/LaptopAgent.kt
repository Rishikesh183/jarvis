package com.jarvis.mobile

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** What the laptop said back. token and name are only ever filled in by a
 * successful pairing; every other call leaves them null. */
data class AgentReply(
    val ok: Boolean,
    val output: String,
    val token: String? = null,
    val name: String? = null,
)

// The phone half of the laptop agent.
//
// Everything here is one shape — POST a named operation, get text back —
// which is why the transport can change later without touching anything
// else. LAN today; pointing BASE_URL at a Tailscale address or a Cloudflare
// tunnel is a one-line change, because NAT traversal is the laptop's
// problem, not this file's.
object LaptopAgent {
    private const val TAG = "JarvisLaptop"

    /** Where a call goes, decided per call instead of at build time.
     *
     * Was a single compiled-in URL and token, which meant one laptop and a
     * rebuild to change anything — including when DHCP moved its address.
     * Now a command can name a machine ("on my work laptop") and anything
     * paired is reachable. */
    private fun target(context: android.content.Context, deviceName: String?): PairedDevice? =
        DeviceStore.resolve(context, deviceName)

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        // Generous, because the laptop may be running a build. The agent
        // caps its own work below this, so a hang there surfaces as its
        // timeout message rather than ours.
        .readTimeout(200, TimeUnit.SECONDS)
        .build()

    fun isConfigured(context: android.content.Context): Boolean =
        DeviceStore.resolve(context) != null

    /** Sends one operation. Never throws — a laptop that's asleep, off the
     * network, or simply not running the agent is an ordinary outcome
     * here, not an error worth crashing a voice command over. */
    suspend fun call(
        context: android.content.Context,
        op: String,
        params: Map<String, Any?> = emptyMap(),
        deviceName: String? = null,
    ): AgentReply =
        withContext(Dispatchers.IO) {
            val device = target(context, deviceName)
                ?: return@withContext AgentReply(
                    false,
                    if (deviceName.isNullOrBlank()) {
                        "no laptop is paired yet — open the Jarvis app and add one"
                    } else {
                        "I don't have a laptop called $deviceName"
                    },
                )

            val payload = JSONObject().apply {
                put("op", op)
                params.forEach { (key, value) -> if (value != null) put(key, value) }
            }
            Log.d(TAG, "-> ${device.name} $op $params")

            try {
                val request = Request.Builder()
                    .url(device.url)
                    .addHeader("X-Jarvis-Token", device.token)
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).awaitResponse().use { response ->
                    val raw = response.body?.string().orEmpty()
                    Log.d(TAG, "<- ${response.code} ${raw.take(300)}")
                    if (response.code == 401) {
                        return@withContext AgentReply(false, "the laptop rejected my token")
                    }
                    val json = JSONObject(raw)
                    AgentReply(json.optBoolean("ok", false), json.optString("output"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "laptop call failed", e)
                AgentReply(false, explain(e))
            }
        }

    /** Turns a network failure into the one thing worth checking.
     *
     * The old message named three possible causes at once, which is close
     * to naming none: the user checks the two that are fine and never
     * reaches the one that isn't. Confirmed real failure — "check it's
     * awake and on the same wifi" was shown when the laptop was awake, on
     * the right wifi, and simply not running the agent. These cases arrive
     * as different exceptions, so they can be told apart. */
    private fun explain(e: Exception): String = when (e) {
        // A refusal means something was there to say no.
        is java.net.ConnectException ->
            "Your laptop is there, but the Jarvis agent isn't running on it. " +
                "Start it and try again."

        // Silence. The tempting reading is "firewall or wrong network", and
        // that was this message's first version — but on Windows a closed
        // port DROPS an inbound packet rather than refusing it, so an agent
        // that simply isn't running looks identical to a blocked one from
        // here. Confirmed the hard way: the message sent the user checking
        // wifi and firewall twice when the agent was just stopped, both
        // times after a reboot had killed it. So the likeliest cause goes
        // first, and the network comes second.
        is java.net.SocketTimeoutException ->
            "No answer from your laptop. Most likely the Jarvis agent isn't running — " +
                "a restart or an update will have stopped it. If it is running, " +
                "then it's the firewall or a different network."

        is java.net.UnknownHostException ->
            "I can't find that laptop address. Check the address in the app's settings."

        // No route at all — usually the phone is on mobile data, or the
        // laptop's IP has changed since the app was built.
        is java.net.NoRouteToHostException, is java.net.SocketException ->
            "I can't reach your laptop's network. Check you're both on the same wifi, " +
                "and that its address hasn't changed."

        else -> "I couldn't reach your laptop: ${e.message ?: e.javaClass.simpleName}"
    }

    /** A cheap round trip, for when the only question is whether any of
     * this is working at all. */
    suspend fun ping(context: android.content.Context): AgentReply = call(context, "ping")
}
