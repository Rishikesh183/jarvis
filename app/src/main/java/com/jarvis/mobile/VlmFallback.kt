package com.jarvis.mobile

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** A control the vision model spotted, with where to tap it. Coordinates
 * are already in real screen pixels. */
data class VisualElement(val label: String, val x: Float, val y: Float)

// Last-resort perception for apps that expose nothing useful to
// accessibility — custom-drawn UIs, games, some players. OmniParser reads
// the screenshot and reports the controls it can see, which we then tap by
// coordinate.
//
// Only runs when the accessibility tree comes back empty, so the normal
// path stays fast and free; this is slow (a round trip to a hosted model)
// and worth avoiding whenever the tree is readable.
object VlmFallback {
    private const val TAG = "JarvisVlm"

    // Replicate for now; swap these two for the modal.com endpoint later —
    // nothing else in this file should need to change.
    private const val ENDPOINT = "https://api.replicate.com/v1/models/microsoft/omniparser-v2/predictions"
    private val API_KEY get() = BuildConfig.REPLICATE_API_KEY

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private var cachedKey: String? = null
    private var cachedElements = emptyList<VisualElement>()

    fun isConfigured(): Boolean = API_KEY.isNotBlank()

    /** Screenshot in, tappable elements out. Returns empty on any failure —
     * a vision fallback that throws would be worse than one that simply
     * doesn't fire. */
    suspend fun detectElements(pngBytes: ByteArray, screenW: Int, screenH: Int): List<VisualElement> =
        withContext(Dispatchers.IO) {
            if (!isConfigured()) {
                Log.d(TAG, "no Replicate key set — vision fallback disabled")
                return@withContext emptyList()
            }

            val key = "$screenW:$screenH:" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(pngBytes).contentToString()
            if (key == cachedKey) return@withContext cachedElements
            if (!UsageStats.reserveVisionCall()) return@withContext emptyList()
            UsageStats.recordVlmCall(null)
            try {
                val dataUri = "data:image/png;base64," +
                    Base64.encodeToString(pngBytes, Base64.NO_WRAP)

                val body = JSONObject()
                    .put("input", JSONObject().put("image", dataUri))
                    .toString()
                    .toRequestBody("application/json".toMediaType())

                val request = Request.Builder()
                    .url(ENDPOINT)
                    .addHeader("Authorization", "Bearer $API_KEY")
                    // Blocks until the prediction finishes instead of making
                    // us poll for it.
                    .addHeader("Prefer", "wait")
                    .post(body)
                    .build()

                client.newCall(request).awaitResponse().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        Log.e(TAG, "omniparser call failed: ${response.code} ${raw.take(300)}")
                        return@withContext emptyList()
                    }
                    // Logged in full the first time so the real output shape
                    // can be confirmed and parsed properly.
                    Log.d(TAG, "omniparser raw output: ${raw.take(1500)}")

                    // Replicate reports how long the prediction actually ran
                    // for; that's what it bills on, so it's the only honest
                    // basis for a cost figure.
                    val predictTime = runCatching {
                        JSONObject(raw).optJSONObject("metrics")?.optDouble("predict_time")
                            ?.takeIf { !it.isNaN() }
                    }.getOrNull()
                    Log.d(TAG, "omniparser predict_time: ${predictTime ?: "unknown"}s")
                    UsageStats.recordVlmTime(predictTime)

                    parseElements(raw, screenW, screenH).also {
                        if (it.isNotEmpty()) {
                            cachedKey = key
                            cachedElements = it
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "omniparser call errored", e)
                emptyList()
            }
        }

    /** Pulls labelled boxes out of the prediction payload.
     *
     * Written defensively on purpose: the exact field names and whether
     * coordinates come back normalised (0-1) or in pixels still need
     * confirming against real output, so this accepts several shapes rather
     * than assuming one and silently returning nothing. */
    private fun parseElements(raw: String, screenW: Int, screenH: Int): List<VisualElement> {
        val root = JSONObject(raw)
        val output = root.opt("output") ?: return emptyList()

        val array = when (output) {
            is JSONArray -> output
            is JSONObject -> output.optJSONArray("elements")
                ?: output.optJSONArray("parsed_content")
                ?: return emptyList()
            is String -> runCatching { JSONArray(output) }.getOrNull() ?: return emptyList()
            else -> return emptyList()
        }

        val elements = mutableListOf<VisualElement>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val label = listOf("content", "label", "text", "caption")
                .firstNotNullOfOrNull { item.optString(it, "").takeIf { s -> s.isNotBlank() } }
                ?: continue

            val box = item.optJSONArray("bbox") ?: item.optJSONArray("box") ?: continue
            if (box.length() < 4) continue

            // bbox is [x1, y1, x2, y2]; tap the middle of it.
            val cx = (box.optDouble(0) + box.optDouble(2)) / 2.0
            val cy = (box.optDouble(1) + box.optDouble(3)) / 2.0
            // Values <= 1 mean the model returned them normalised.
            val normalised = cx <= 1.0 && cy <= 1.0
            val x = if (normalised) cx * screenW else cx
            val y = if (normalised) cy * screenH else cy

            elements.add(VisualElement(label.trim(), x.toFloat(), y.toFloat()))
        }
        Log.d(TAG, "omniparser found ${elements.size} elements")
        return elements
    }
}
